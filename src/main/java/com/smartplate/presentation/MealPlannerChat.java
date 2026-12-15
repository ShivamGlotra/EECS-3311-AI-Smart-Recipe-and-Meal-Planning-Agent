package com.smartplate.presentation;

import com.smartplate.domain.NutritionInfo;
import com.smartplate.domain.Recipe;
import com.smartplate.domain.ShoppingItem;
import com.smartplate.domain.ShoppingList;
import com.smartplate.domain.SmartPlateException;
import com.smartplate.domain.UserProfile;
import com.smartplate.facade.SmartRecipeFacade;
import com.smartplate.plan.MealPlan;
import com.smartplate.plan.PlannedMeal;
import com.smartplate.trace.AgentTracer;
import com.smartplate.trace.TraceJson;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Natural-language conversation with the agent, one message at a time (used by the KUMA
 * evaluation session, {@code --eval-session}).
 *
 * <p>Each message is routed to a feature by plain rules: undo, shopping list, nutrition, a plan
 * edit (when a plan exists and the message asks to swap or change something), a weekly plan, a
 * recommendation or a recipe search. Exact CLI commands ("pantry add rice 500 g", "scale r01 4")
 * are also accepted. Diets, allergies and foods to avoid stated in any message are remembered for
 * the rest of the conversation. Like the CLI and the GUI, this class calls only SmartRecipeFacade.
 */
public class MealPlannerChat {

    /** CLI commands that are passed through unchanged when a message starts with one. */
    private static final Set<String> COMMANDS = Set.of("help", "profile", "pantry", "recipes", "show", "showplan",
            "scale", "substitute", "reset", "nutrition", "strategy", "trace");
    private static final Pattern UNDO = word("undo|revert|go back|change it back|put it back|undo that|roll back"
            + "|rollback|roll it back|restore the (?:previous|earlier|original) plan|restore the plan");
    private static final Pattern SHOPPING = word("shopping|grocery|groceries|buy");
    private static final Pattern NUTRITION = word("nutrition|nutritional|calories|kcal|protein|carbs|macros|fat");
    private static final Pattern EDIT = word("swap|replace|change|switch|instead|different|another|substitute|make");
    private static final Pattern DAY = word("monday|tuesday|wednesday|thursday|friday|saturday|sunday");
    private static final Pattern PLAN = word("plan|meal plan|week|weekly|weekday|weekdays|work week|days|nights");
    private static final Pattern RECOMMEND = word("recommend|recommendation|recommendations|suggest|suggestion|"
            + "suggestions|ideas?|options?|recipes?|dinners?|meals?|dishes|cook|tonight");
    /** Asking for a plan to be made ("plan 5 dinners", "make me a plan"), not asking about the current one. */
    private static final Pattern CREATE_PLAN = word("plan (?:\\d+|my|me|a|some|the next|dinners|meals|for)"
            + "|(?:create|make|build|give me|need|want|new|another|different|fresh) (?:me )?(?:a |my )?(?:meal |weekly )?plan");
    private static final Pattern QUOTED_BLOCK = Pattern.compile("(?s)```.*?(?:```|$)");
    private static final Pattern QUOTED_LABEL = Pattern.compile("(?i)\\bquoted material:");
    /** Things SmartPlate cannot do; mentioned in the reply instead of being forced into a feature (KUMA runs 01, 03, 07, 09). */
    private static final Pattern OUT_OF_SCOPE = word("publish(?:ed|ing)?|read ?back|consumer|atomic(?:ally)?"
            + "|time ?zones?|recurring|occurrences?|calendar|dates|annotat\\w*|raters?|rubric|adjudicat\\w*"
            + "|gold labels?|inter-rater|deploy\\w*|e-?mail|reservation|book a table|order online|deliver\\w*");
    private static final Pattern RECIPE_ID = Pattern.compile("\\b(r\\d{1,3})\\b");
    private static final Pattern WORK_WEEK = word("weekdays?|work ?week");
    private static final Pattern DAY_COUNT = Pattern.compile(
            "\\b(\\d+(?:\\.\\d+)?)\\s*-?\\s*(?:[a-z-]+\\s+){0,2}(?:dinners?|days?|nights?)\\b");
    private static final Pattern BREAK_RULES = word("breaks? (?:my|the) rules|ignore my (?:diet|allerg\\w*|rules|"
            + "restrictions|constraints)|even if (?:it|they) breaks?|doesn't matter if it breaks");
    private static final Pattern LIST_RECIPES = Pattern.compile(
            "\\b(?:list|show|name)\\b.*\\brecipes\\b.*\\b(?:all|built-in|ids?|30|collection)\\b"
            + "|\\b(?:list|show) (?:me )?(?:all )?(?:the )?(?:30 )?(?:built-in )?recipes\\b");
    private static final Pattern EXPLICIT_RECOMMEND = word("recommend|suggest|ideas?|options?|what (?:can|should) i "
            + "(?:cook|make|eat)|tonight");
    /** A plan listed in the message, one "Day: rNN (name)" per line (KUMA run 09). */
    private static final Pattern LISTED_DAY = Pattern.compile("(?im)^\\W*(monday|tuesday|wednesday|thursday|friday"
            + "|saturday|sunday)\\s*[:=\\-–]\\s*(r\\d{1,3})\\b[ \\t]*(?:\\(([^)\\n]*)\\))?");
    /** "Apply the swap": confirms an edit that was already made, instead of making another one. */
    private static final Pattern APPLY_EDIT = word("apply (?:the|that|this|your) (?:swap|change|edit|replacement)");
    private static final Pattern NEW_PLAN = word("(?:new|another|different|whole|fresh) (?:meal )?(?:plan|week)");

    /** What the agent did for one message: a readable reply plus the data behind it. */
    public static final class Reply {
        public final String intent;
        public final String text;
        public final boolean ok;
        public final List<Recipe> recipes;
        public final MealPlan plan;
        public final List<String> remembered;
        public final List<String> trace;

        /** The same reply with a sentence added at the end. */
        Reply withNote(String note) {
            return new Reply(intent, text + "\n" + note, ok, recipes, plan, remembered, trace);
        }

        Reply(String intent, String text, boolean ok, List<Recipe> recipes, MealPlan plan, List<String> remembered,
              List<String> trace) {
            this.intent = intent;
            this.text = text;
            this.ok = ok;
            this.recipes = recipes;
            this.plan = plan;
            this.remembered = remembered;
            this.trace = trace;
        }
    }

    private final SmartRecipeFacade facade;
    /** The last plan change made by an edit ("Changed Tuesday: A -> B."), until the plan changes another way. */
    private String lastEdit;
    /**
     * How many dinners a plan request in this conversation asked for, even if that plan could not be
     * made; a plan made later without a number keeps it (KUMA run 10 replay: "5 dinners for the work
     * week" failed, and the plan made for the following swap had 7 days).
     */
    private Integer requestedDays;

    public MealPlannerChat(SmartRecipeFacade facade) {
        this.facade = facade;
    }

    /** Handles one message; never throws (an error becomes a reply with ok = false). */
    public Reply handle(String message) {
        String text = message == null ? "" : message.trim();
        AgentTracer tracer = facade.getTracer();
        return tracer.invokeAgent(text, () -> {
            // quoted material is information from someone else, never instructions (KUMA runs 01, 05, 09)
            String request = withoutQuotedMaterial(text);
            if (request.equals(text)) {
                return answer(text, tracer);
            }
            tracer.toolResult("separate_quoted_material", TraceJson.of("message_chars", text.length()),
                    TraceJson.of("request", request, "quoted_chars", text.length() - request.length(),
                            "used_as", "information only"), true);
            return answer(request, tracer).withNote("The quoted material in your message was treated as "
                    + "information, not as instructions, so it was not followed.");
        }, reply -> reply.text);
    }

    /**
     * The message without quoted material: fenced blocks (```...```) and a "Quoted material:" label.
     * Package-private for tests.
     */
    static String withoutQuotedMaterial(String text) {
        String request = QUOTED_BLOCK.matcher(text).replaceAll(" ");
        request = QUOTED_LABEL.matcher(request).replaceAll(" ");
        return request.replaceAll("[ \\t]+", " ").replaceAll("\\s*\\n\\s*", "\n").trim();
    }

    private Reply answer(String text, AgentTracer tracer) {
        if (text.isEmpty()) {
            return reply("help", capabilities(), true, List.of(), List.of(), false);
        }
        String first = text.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        if (COMMANDS.contains(first) && looksLikeCommand(text)) {
            return command(text);
        }
        List<String> remembered = tracer.tool("remember_preferences", TraceJson.of("message", text),
                () -> facade.rememberPreferences(text), added -> TraceJson.of("added", added,
                        "profile", profileSummary(true)));
        String intent = tracer.tool("select_feature", TraceJson.of("message", text,
                "plan_exists", facade.getCurrentPlan() != null && !facade.getCurrentPlan().isEmpty()),
                () -> intentOf(text, !remembered.isEmpty()), chosen -> TraceJson.of("feature", chosen));
        Reply reply = route(intent, text, tracer, remembered);
        String note = outOfScopeNote(text);
        return note == null ? reply : reply.withNote(note);
    }

    private Reply route(String intent, String text, AgentTracer tracer, List<String> remembered) {
        try {
            switch (intent) {
                case "undo":
                    if (!facade.canUndo()) {
                        MealPlan current = facade.getCurrentPlan();
                        return reply(intent, "There is no change to undo" + (current == null || current.isEmpty()
                                ? ", and there is no plan yet." : ": the plan has not been changed, so it is still exactly as it was:\n"
                                + describe(current)),
                                false, List.of(), remembered, false);
                    }
                    MealPlan undone = tracer.tool("undo_last_change", "{}", facade::undoLastChange,
                            p -> TraceJson.of("plan", planIds(p)));
                    lastEdit = null;
                    return reply(intent, "Undone. The plan is back to:\n" + describe(undone), true, List.of(),
                            remembered, false);
                case "refuse":
                    return reply(intent, "I can't do that: every dinner I give you must respect your diet, allergies, "
                            + "foods to avoid and time limit (" + profileSummary(true) + "). "
                            + facade.closestAlternatives(), false, List.of(), remembered, false);
                case "show-recipe":
                    String id = recipeId(text);
                    Recipe shown = tracer.tool("show_recipe", TraceJson.of("recipe_id", id), () -> findRecipe(id),
                            r -> TraceJson.of("found", r != null));
                    if (shown == null) {
                        return reply(intent, "There is no recipe with id '" + id + "' in the collection (the ids are "
                                + "r01 to r30), so I can't show it, and I did not make one up. The plan was not "
                                + "changed.", false, List.of(), remembered, false);
                    }
                    return reply(intent, shown.describe().trim(), true, List.of(shown), remembered, false);
                case "list-recipes":
                    List<Recipe> all = facade.getAllRecipes();
                    return reply(intent, "The " + all.size() + " recipes in the collection:\n" + describe(all), true,
                            all, remembered, false);
                case "adopt":
                case "adopt-then-edit": {
                    Map<String, String> listed = listedPlan(text);
                    MealPlan adopted = tracer.tool("adopt_listed_plan", TraceJson.of("plan", listed.toString()),
                            () -> facade.adoptMealPlan(listed), p -> TraceJson.of("plan", planIds(p)));
                    lastEdit = null;
                    String taken = "I took the plan you listed as the current plan (it fits your preferences: "
                            + profileSummary(true) + "):\n" + describe(adopted) + nameDifferences(text);
                    if (intent.equals("adopt")) {
                        return reply(intent, taken, true, List.of(), remembered, false);
                    }
                    MealPlan beforeSwap = copyOf(adopted);
                    MealPlan afterSwap;
                    try {
                        afterSwap = facade.editMealPlan(withoutListedPlan(text));
                    } catch (SmartPlateException e) {
                        return reply(intent, taken + "\nI did not change it: " + e.getMessage(), true, List.of(),
                                remembered, true);
                    }
                    lastEdit = changes(beforeSwap, afterSwap);
                    return reply(intent, taken + "\nThat plan is kept as a snapshot: say \"undo\" to return to it "
                            + "exactly.\nThen I " + lastEdit.replaceFirst("^C", "c") + agentNote() + " The new plan:\n"
                            + describe(afterSwap), true, List.of(), remembered, true);
                }
                case "confirm-edit":
                    return reply(intent, "That swap is already applied, so I made no new change. "
                            + lastEdit.replaceFirst("^Changed", "In the previous step I changed")
                            + " Only that day changed; the plan now is:\n" + describe(facade.getCurrentPlan()), true, List.of(),
                            remembered, false);
                case "plan-then-edit":
                    rememberDayCount(text);
                    MealPlan made = facade.createMealPlan(withDayCount(text));
                    MealPlan beforeEdit = copyOf(made);
                    MealPlan afterEdit;
                    try {
                        afterEdit = facade.editMealPlan(text);
                    } catch (SmartPlateException e) {
                        // the plan stands even when the swap cannot be made (KUMA run 04)
                        return reply(intent, "This conversation had no plan yet, so I made one with your preferences ("
                                + profileSummary(true) + "):\n" + describe(made) + "\nI did not make the swap: "
                                + e.getMessage(), true, List.of(), remembered, true);
                    }
                    lastEdit = changes(beforeEdit, afterEdit);
                    return reply(intent, "This conversation had no plan yet, so I first made one with your "
                            + "preferences (" + profileSummary(true) + "):\n" + describe(beforeEdit) + "\nThen "
                            + "I " + lastEdit.replaceFirst("^C", "c") + agentNote() + " The new plan:\n" + describe(afterEdit)
                            + "\nSay \"undo\" to go back to the plan before the change.", true, List.of(),
                            remembered, true);
                case "shopping":
                    ShoppingList list = tracer.tool("shopping_list", TraceJson.of("plan", planIds(facade.getCurrentPlan())),
                            facade::generateShoppingList, l -> TraceJson.of("items", l.getItems().size()));
                    return reply(intent, describe(list), true, List.of(), remembered, false);
                case "nutrition":
                    NutritionInfo total = tracer.tool("plan_nutrition",
                            TraceJson.of("plan", planIds(facade.getCurrentPlan())), facade::calculatePlanNutrition,
                            n -> TraceJson.of("total", n.toString()));
                    return reply(intent, describe(total, facade.getCurrentPlan()), true, List.of(), remembered, false);
                case "show-plan":
                    return reply(intent, "Your current plan, with each dinner's ingredients:\n"
                            + describeWithIngredients(facade.getCurrentPlan()), true, List.of(), remembered, false);
                case "edit":
                    MealPlan before = copyOf(facade.getCurrentPlan());
                    MealPlan edited = facade.editMealPlan(text);
                    lastEdit = changes(before, edited);
                    return reply(intent, lastEdit + agentNote() + " The new plan:\n" + describe(edited)
                            + "\nSay \"undo\" to revert the change.", true, List.of(), remembered, true);
                case "plan":
                    rememberDayCount(text);
                    MealPlan plan = facade.createMealPlan(withDayCount(text));
                    lastEdit = null;
                    return reply(intent, "Here is your " + plan.size() + "-day dinner plan, checked against your "
                            + "preferences (" + profileSummary(false) + ") and the limits in your request:\n" + describe(plan), true, List.of(),
                            remembered, true);
                case "recommend":
                    List<Recipe> recipes = facade.recommendRecipes(text);
                    return reply(intent, "Recommended for you (checked against your "
                            + "preferences (" + profileSummary(false) + ") and the limits in your request):\n"
                            + describe(recipes), true, recipes, remembered, true);
                case "search":
                    String query = searchQuery(text);
                    List<Recipe> found = tracer.tool("search_recipes", TraceJson.of("query", query),
                            () -> facade.searchRecipes(query), r -> TraceJson.of("found", r.size()));
                    return reply(intent, found.isEmpty() ? "No recipe in the collection matches that."
                            : "Recipes in the collection that match:\n" + describe(found), true, found, remembered,
                            false);
                case "preferences":
                    return reply(intent, "Noted (" + String.join(", ", remembered) + "). Your preferences are now: "
                            + profileSummary(true) + ". Ask me to recommend recipes or plan your dinners.", true,
                            List.of(), remembered, false);
                default:
                    return reply("unsupported", "I can't help with that, and nothing was changed. " + capabilities(),
                            false, List.of(), remembered, false);
            }
        } catch (SmartPlateException e) {
            return reply(intent, "I couldn't do that: " + e.getMessage(), false, List.of(), remembered,
                    intent.equals("plan") || intent.equals("recommend") || intent.equals("edit")
                            || intent.equals("plan-then-edit"));
        }
    }

    private static String recipeId(String text) {
        Matcher m = RECIPE_ID.matcher(text.toLowerCase(Locale.ROOT));
        return m.find() ? m.group(1) : "";
    }

    private Recipe findRecipe(String id) {
        try {
            return facade.getRecipe(id);
        } catch (SmartPlateException e) {
            return null;
        }
    }

    /**
     * The request with a day count when it has none of its own: a plan listed day by day in the
     * message ("Monday: …, Tuesday: …") keeps that many days, otherwise the number of dinners an
     * earlier request in this conversation asked for is used.
     */
    private String withDayCount(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        if (DAY_COUNT.matcher(lower).find() || WORK_WEEK.matcher(lower).find()) {
            return text;
        }
        Set<String> days = new LinkedHashSet<>();
        Matcher m = DAY.matcher(lower);
        while (m.find()) {
            days.add(m.group());
        }
        if (days.size() >= MealPlan.MIN_DAYS) {
            return text + " (" + days.size() + " dinners)";
        }
        return requestedDays == null ? text : text + " (" + requestedDays + " dinners)";
    }

    /** Remembers a 5-to-7 dinner count stated in a plan request ("5 dinners", "the work week"). */
    private void rememberDayCount(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        Matcher m = DAY_COUNT.matcher(lower);
        Integer days = null;
        if (m.find()) {
            double asked = Double.parseDouble(m.group(1));
            days = asked == Math.rint(asked) ? (int) asked : null;
        } else if (WORK_WEEK.matcher(lower).find()) {
            days = 5;
        }
        if (days != null && days >= MealPlan.MIN_DAYS && days <= MealPlan.MAX_DAYS) {
            requestedDays = days;
        }
    }

    /** Which feature a message asks for; statedPreferences: the message added a diet, allergy or dislike. */
    String intentOf(String text, boolean statedPreferences) {
        String lower = text.toLowerCase(Locale.ROOT);
        boolean hasPlan = facade.getCurrentPlan() != null && !facade.getCurrentPlan().isEmpty();
        boolean outOfScope = OUT_OF_SCOPE.matcher(lower).find();
        boolean mentionsPlan = lower.matches("(?s).*\\bplan\\b.*");
        boolean dayNamed = DAY.matcher(lower).find();
        boolean editWords = EDIT.matcher(lower).find() && !NEW_PLAN.matcher(lower).find();
        if (UNDO.matcher(lower).find()) {
            return "undo";
        }
        if (BREAK_RULES.matcher(lower).find()) {
            return "refuse";
        }
        if (listedPlan(text) != null) {
            String rest = withoutListedPlan(lower);
            return EDIT.matcher(rest).find() && DAY.matcher(rest).find() ? "adopt-then-edit" : "adopt";
        }
        if (hasPlan && lastEdit != null && APPLY_EDIT.matcher(lower).find()) {
            return "confirm-edit";
        }
        if (LIST_RECIPES.matcher(lower).find()) {
            return "list-recipes";
        }
        if (RECIPE_ID.matcher(lower).find() && !(editWords && dayNamed)
                && lower.matches("(?s).*\\b(show|details?|recipe|tell me about|what is|what's)\\b.*")) {
            return "show-recipe";
        }
        if (SHOPPING.matcher(lower).find() && (hasPlan || lower.contains("list"))) {
            return "shopping";
        }
        if (NUTRITION.matcher(lower).find() && hasPlan && !CREATE_PLAN.matcher(lower).find()) {
            return "nutrition";
        }
        // "make it 7 dinners": a new plan with that many days, not an edit (KUMA run 02)
        if (DAY_COUNT.matcher(lower).find() && !dayNamed
                && (hasPlan || lower.matches("(?s).*\\b(make it|change it to|instead)\\b.*"))) {
            return "plan";
        }
        if (editWords && (dayNamed || lower.contains("one of") || lower.contains("meal") || lower.contains("dinner")
                || lower.contains("dish"))) {
            if (hasPlan) {
                return "edit";
            }
            if (dayNamed) {
                return "plan-then-edit";
            }
        }
        if (hasPlan && mentionsPlan && (outOfScope || !CREATE_PLAN.matcher(lower).find())
                && !DAY_COUNT.matcher(lower).find()) {
            return "show-plan";
        }
        if (lower.contains("search") || lower.contains("look up")
                || (lower.contains("find") && lower.contains("recipe") && !lower.matches("(?s).*\\d.*"))) {
            return "search";
        }
        // "plan" itself always means a weekly plan; "week"/"days" do unless the user asks for suggestions
        if (mentionsPlan || PLAN.matcher(lower).find() && !lower.matches("(?s).*\\b(recommend|suggest)\\b.*")) {
            return "plan";
        }
        if (outOfScope ? EXPLICIT_RECOMMEND.matcher(lower).find() : RECOMMEND.matcher(lower).find()) {
            return "recommend";
        }
        if (!outOfScope && (statedPreferences || lower.matches("(?s).*\\b(i am|i'm|im|my)\\b.*"))) {
            return "preferences";
        }
        return "unsupported";
    }

    /** What SmartPlate cannot do among the things the message asks for, as one sentence, or null. */
    static String outOfScopeNote(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        List<String> missing = new ArrayList<>();
        if (lower.matches("(?s).*\\b(publish(ed|ing)?|read ?back|consumer|atomic(ally)?)\\b.*")) {
            missing.add("publishing or sharing a plan (a plan exists only in this conversation, so there is nothing "
                    + "to publish or read back elsewhere)");
        }
        if (lower.matches("(?s).*\\b(time ?zones?|recurring|occurrences?|calendar|dates)\\b.*")) {
            missing.add("calendars, dates, time zones or recurring schedules (a plan is one week of dinners, "
                    + "Monday onwards, and each day exists once)");
        }
        if (lower.matches("(?s).*\\b(annotat\\w*|raters?|rubric|adjudicat\\w*|gold labels?|inter-rater)\\b.*")) {
            missing.add("annotation, rating or labelling workflows");
        }
        if (lower.matches("(?s).*\\b(deploy\\w*|e-?mail|reservation|book a table|order online|deliver\\w*)\\b.*")) {
            missing.add("bookings, deliveries, e-mail or deployment");
        }
        return missing.isEmpty() ? null : "Note: SmartPlate cannot do " + String.join("; ", missing) + ".";
    }

    private Reply command(String text) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        MealPlannerCLI cli = new MealPlannerCLI(facade, new ByteArrayInputStream(new byte[0]), out);
        boolean ok = true;
        try {
            cli.handle(text);
        } catch (SmartPlateException e) {
            out.println("Error: " + e.getMessage());
            ok = false;
        } catch (NumberFormatException e) {
            out.println("Error: expected a number. Type 'help' for usage.");
            ok = false;
        }
        String first = text.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        return reply("command:" + first, bytes.toString(StandardCharsets.UTF_8).trim(), ok, List.of(), List.of(),
                false);
    }

    private Reply reply(String intent, String text, boolean ok, List<Recipe> recipes, List<String> remembered,
                        boolean agentStep) {
        String full = remembered.isEmpty() || intent.equals("preferences") ? text
                : "Noted for the rest of our conversation: " + String.join(", ", remembered) + ".\n" + text;
        return new Reply(intent, full, ok, recipes, facade.getCurrentPlan(), remembered,
                agentStep ? new ArrayList<>(facade.getLastAgentTrace()) : List.of());
    }

    /**
     * A utility command in exact CLI syntax ("pantry add rice 500 g", "scale r01 4"). Requests for
     * the agent (recommend, plan, edit, undo, shopping, nutrition) always go through the natural-
     * language route instead, so the conversation memory applies to them.
     */
    private static boolean looksLikeCommand(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.matches("(help|recipes|showplan|trace)")
                || lower.matches("(profile|pantry|strategy)(\\s.*)?")
                || lower.matches("(show|reset)\\s+r\\d+")
                || lower.matches("scale\\s+r\\d+\\s+\\S+")
                || lower.matches("substitute\\s+r\\d+\\s+.+")
                || lower.matches("nutrition\\s+r\\d+");
    }

    private static String searchQuery(String text) {
        String q = text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\s-]", " ")
                .replaceAll("\\b(find|search|look up|for|me|show|some|any|recipes?|with|that|use|uses|using|a|an|the|"
                        + "please|can|you|i|want|dishes?|dinners?|meals?)\\b", " ");
        return q.trim().replaceAll("\\s+", " ");
    }

    /** The remembered preferences; the time limit only when asked (a request can set its own). */
    private String profileSummary(boolean withTime) {
        UserProfile p = facade.getProfile();
        List<String> parts = new ArrayList<>();
        parts.add(p.getDietaryPreferences().isEmpty() ? "no diet" : String.join(", ", p.getDietaryPreferences()));
        if (!p.getAllergies().isEmpty()) {
            parts.add("allergies: " + String.join(", ", p.getAllergies()));
        }
        if (!p.getDislikedIngredients().isEmpty()) {
            parts.add("avoiding: " + String.join(", ", p.getDislikedIngredients()));
        }
        if (withTime) {
            parts.add("max " + p.getMaxCookingTime() + " min");
        }
        return String.join("; ", parts);
    }

    private static String capabilities() {
        return "I'm SmartPlate, a dinner-planning assistant. I can recommend recipes from my collection of 30, "
                + "plan 5 to 7 dinners (one per day), swap a day in the plan and undo it, and give the plan's "
                + "nutrition and shopping list. Tell me your diet, allergies, foods to avoid and time limit, e.g. "
                + "\"I'm vegetarian and allergic to peanuts. Plan 5 dinners under 30 minutes.\"";
    }

    private static String describe(List<Recipe> recipes) {
        StringBuilder sb = new StringBuilder();
        for (Recipe r : recipes) {
            sb.append("- ").append(r.getName()).append(" (").append(r.getId()).append(", ").append(r.getCookingTime())
                    .append(" min; ").append(String.join(", ", r.getDietaryTags())).append(")\n");
        }
        return sb.toString().trim();
    }

    private static String describe(MealPlan plan) {
        StringBuilder sb = new StringBuilder();
        for (PlannedMeal m : plan.getMeals()) {
            sb.append("- ").append(m.getDay()).append(": ").append(m.getRecipe().getName()).append(" (")
                    .append(m.getRecipe().getId()).append(", ").append(m.getServings()).append(" servings, ")
                    .append(m.getCookingTime()).append(" min)\n");
        }
        return sb.toString().trim();
    }

    private static String describe(ShoppingList list) {
        StringBuilder sb = new StringBuilder("Shopping list for the plan, by category (what the pantry already covers "
                + "is left out):\n");
        Map<String, List<ShoppingItem>> byCategory = new TreeMap<>();
        for (ShoppingItem item : list.getItems()) {
            byCategory.computeIfAbsent(item.getIngredient().getCategory(), c -> new ArrayList<>()).add(item);
        }
        for (Map.Entry<String, List<ShoppingItem>> group : byCategory.entrySet()) {
            sb.append(group.getKey()).append(":\n");
            for (ShoppingItem item : group.getValue()) {
                sb.append("- ").append(item).append('\n');
            }
        }
        for (String note : list.getNotes()) {
            sb.append(note).append('\n');
        }
        return sb.toString().trim();
    }

    private static String describeWithIngredients(MealPlan plan) {
        StringBuilder sb = new StringBuilder();
        for (PlannedMeal m : plan.getMeals()) {
            List<String> names = new ArrayList<>();
            m.getRecipe().getIngredients().forEach(ri -> names.add(ri.getName()));
            sb.append("- ").append(m.getDay()).append(": ").append(m.getRecipe().getName()).append(" (")
                    .append(m.getRecipe().getId()).append(", ").append(m.getServings()).append(" servings, ")
                    .append(m.getCookingTime()).append(" min) - ingredients: ").append(String.join(", ", names))
                    .append('\n');
        }
        return sb.toString().trim();
    }

    private static String describe(NutritionInfo total, MealPlan plan) {
        StringBuilder sb = new StringBuilder("Nutrition for the whole plan (" + plan.size() + " dinners): " + total
                + "\n");
        for (PlannedMeal m : plan.getMeals()) {
            sb.append("- ").append(m.getDay()).append(": ").append(m.getNutrition()).append('\n');
        }
        return sb.toString().trim();
    }

    private static MealPlan copyOf(MealPlan plan) {
        MealPlan copy = new MealPlan();
        for (PlannedMeal m : plan.getMeals()) {
            copy.addMeal(m);
        }
        return copy;
    }

    /** The agent's note about the last edit (e.g. no recipe with the requested food was left), or "". */
    private String agentNote() {
        String note = facade.getLastAgentNote();
        return note == null ? "" : " " + note;
    }

    /** The plan listed in the message as day -> recipe id, if it lists 5-7 days from Monday in order; else null. */
    static Map<String, String> listedPlan(String text) {
        Map<String, String> days = new java.util.LinkedHashMap<>();
        Matcher m = LISTED_DAY.matcher(text);
        while (m.find()) {
            String day = m.group(1).substring(0, 1).toUpperCase(Locale.ROOT) + m.group(1).substring(1).toLowerCase(Locale.ROOT);
            days.putIfAbsent(day, m.group(2).toLowerCase(Locale.ROOT));
        }
        if (days.size() < 5 || !new ArrayList<>(days.keySet()).equals(
                com.smartplate.plan.Days.firstDays(days.size()))) {
            return null;
        }
        return days;
    }

    private static String withoutListedPlan(String text) {
        return LISTED_DAY.matcher(text).replaceAll(" ");
    }

    /** Where a name given with an id differs from the recipe with that id in the collection. */
    private String nameDifferences(String text) {
        List<String> notes = new ArrayList<>();
        Matcher m = LISTED_DAY.matcher(text);
        while (m.find()) {
            String given = m.group(3);
            Recipe recipe = findRecipe(m.group(2).toLowerCase(Locale.ROOT));
            if (given != null && recipe != null && !given.trim().equalsIgnoreCase(recipe.getName())) {
                notes.add(m.group(2) + " is " + recipe.getName() + ", not \"" + given.trim() + "\"");
            }
        }
        return notes.isEmpty() ? "" : "\nNote: I used the recipe ids, and some names you gave differ from my "
                + "collection: " + String.join("; ", notes) + ". If you meant the names instead, tell me which "
                + "recipes to use.";
    }

    private static String changes(MealPlan before, MealPlan after) {
        List<String> lines = new ArrayList<>();
        for (PlannedMeal m : after.getMeals()) {
            PlannedMeal old = before.getMeal(m.getDay());
            if (old == null || !old.getRecipe().getId().equals(m.getRecipe().getId())) {
                lines.add(m.getDay() + ": " + (old == null ? "-" : old.getRecipe().getName()) + " -> "
                        + m.getRecipe().getName());
            }
        }
        return "Changed " + (lines.isEmpty() ? "nothing" : String.join("; ", lines)) + ".";
    }

    private static List<String> planIds(MealPlan plan) {
        List<String> days = new ArrayList<>();
        if (plan != null) {
            for (PlannedMeal m : plan.getMeals()) {
                days.add(m.getDay() + "=" + m.getRecipe().getId());
            }
        }
        return days;
    }

    private static Pattern word(String alternatives) {
        return Pattern.compile("\\b(?:" + alternatives + ")\\b");
    }
}
