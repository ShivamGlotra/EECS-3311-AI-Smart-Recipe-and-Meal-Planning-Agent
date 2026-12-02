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
import java.util.List;
import java.util.Locale;
import java.util.Set;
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
    private static final Pattern UNDO = word("undo|revert|go back|change it back|put it back|undo that");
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

    public MealPlannerChat(SmartRecipeFacade facade) {
        this.facade = facade;
    }

    /** Handles one message; never throws (an error becomes a reply with ok = false). */
    public Reply handle(String message) {
        String text = message == null ? "" : message.trim();
        AgentTracer tracer = facade.getTracer();
        return tracer.invokeAgent(text, () -> answer(text, tracer), reply -> reply.text);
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
        try {
            switch (intent) {
                case "undo":
                    MealPlan undone = tracer.tool("undo_last_change", "{}", facade::undoLastChange,
                            p -> TraceJson.of("plan", planIds(p)));
                    return reply(intent, "Undone. The plan is back to:\n" + describe(undone), true, List.of(),
                            remembered, false);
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
                    return reply(intent, "Your current plan:\n" + describe(facade.getCurrentPlan()), true, List.of(),
                            remembered, false);
                case "edit":
                    MealPlan before = copyOf(facade.getCurrentPlan());
                    MealPlan edited = facade.editMealPlan(text);
                    return reply(intent, changes(before, edited) + "\n" + describe(edited)
                            + "\nSay \"undo\" to revert the change.", true, List.of(), remembered, true);
                case "plan":
                    MealPlan plan = facade.createMealPlan(text);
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
                    return reply("unsupported", "I can't help with that. " + capabilities(), false, List.of(),
                            remembered, false);
            }
        } catch (SmartPlateException e) {
            return reply(intent, "I couldn't do that: " + e.getMessage(), false, List.of(), remembered,
                    intent.equals("plan") || intent.equals("recommend") || intent.equals("edit"));
        }
    }

    /** Which feature a message asks for; statedPreferences: the message added a diet, allergy or dislike. */
    String intentOf(String text, boolean statedPreferences) {
        String lower = text.toLowerCase(Locale.ROOT);
        boolean hasPlan = facade.getCurrentPlan() != null && !facade.getCurrentPlan().isEmpty();
        if (UNDO.matcher(lower).find()) {
            return "undo";
        }
        if (SHOPPING.matcher(lower).find() && (hasPlan || lower.contains("list"))) {
            return "shopping";
        }
        if (NUTRITION.matcher(lower).find() && hasPlan && !CREATE_PLAN.matcher(lower).find()) {
            return "nutrition";
        }
        if (hasPlan && lower.matches(".*\\b(show|see|what's|what is|whats|current|my)\\b.*\\bplan\\b.*")
                && !CREATE_PLAN.matcher(lower).find() && !EDIT.matcher(lower).find()) {
            return "show-plan";
        }
        if (hasPlan && EDIT.matcher(lower).find() && (DAY.matcher(lower).find() || lower.contains("one of")
                || lower.contains("meal") || lower.contains("dinner") || lower.contains("dish"))
                && !NEW_PLAN.matcher(lower).find()) {
            return "edit";
        }
        if (lower.contains("search") || lower.contains("look up")
                || (lower.contains("find") && lower.contains("recipe") && !lower.matches(".*\\d.*"))) {
            return "search";
        }
        // "plan" itself always means a weekly plan; "week"/"days" do unless the user asks for suggestions
        if (lower.matches(".*\\bplan\\b.*")
                || PLAN.matcher(lower).find() && !lower.matches(".*\\b(recommend|suggest)\\b.*")) {
            return "plan";
        }
        if (RECOMMEND.matcher(lower).find()) {
            return "recommend";
        }
        if (statedPreferences || lower.matches(".*\\b(i am|i'm|im|my)\\b.*")) {
            return "preferences";
        }
        return "unsupported";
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
        StringBuilder sb = new StringBuilder("Shopping list for the plan (what the pantry already covers is left out):\n");
        for (ShoppingItem item : list.getItems()) {
            sb.append("- ").append(item).append('\n');
        }
        for (String note : list.getNotes()) {
            sb.append(note).append('\n');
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

    private static String changes(MealPlan before, MealPlan after) {
        List<String> lines = new ArrayList<>();
        for (PlannedMeal m : after.getMeals()) {
            PlannedMeal old = before.getMeal(m.getDay());
            if (old == null || !old.getRecipe().getId().equals(m.getRecipe().getId())) {
                lines.add(m.getDay() + ": " + (old == null ? "-" : old.getRecipe().getName()) + " -> "
                        + m.getRecipe().getName());
            }
        }
        return "Changed " + (lines.isEmpty() ? "nothing" : String.join("; ", lines)) + ". The new plan:";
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
