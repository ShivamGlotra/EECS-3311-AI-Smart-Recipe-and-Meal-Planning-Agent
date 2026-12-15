package com.smartplate.agent;

import com.smartplate.ai.AIModel;
import com.smartplate.ai.AIModelFactory;
import com.smartplate.ai.PromptFormat;
import com.smartplate.command.Command;
import com.smartplate.command.ReplaceMealCommand;
import com.smartplate.domain.DietRules;
import com.smartplate.domain.Pantry;
import com.smartplate.domain.Recipe;
import com.smartplate.domain.RecipeIngredient;
import com.smartplate.domain.SmartPlateException;
import com.smartplate.domain.UserProfile;
import com.smartplate.plan.Days;
import com.smartplate.plan.MealPlan;
import com.smartplate.plan.PlannedMeal;
import com.smartplate.service.RecipeRepository;
import com.smartplate.strategy.RecipeSelectionStrategy;
import com.smartplate.trace.AgentTracer;
import com.smartplate.trace.TraceJson;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The AI agent behind F04 (recommend), F05 (weekly plan) and F06 (edit plan).
 *
 * <p>
 * Every hybrid feature follows the same loop (report section 1.4):
 * <ol>
 * <li>retrieve recipes from RecipeRepository;</li>
 * <li>the RecipeSelectionStrategy shortlists candidates (Strategy pattern, this
 * class is the Context);</li>
 * <li>the AIModel chooses among the candidates (Adapter pattern, this class is
 * the Client);</li>
 * <li>ConstraintValidator checks the choice with deterministic code;</li>
 * <li>if there are violations, ask the AI once more with the violation
 * messages;</li>
 * <li>return a valid result, or report the failure. An invalid result is never
 * returned.</li>
 * </ol>
 * Each step is written to a trace that the CLI and GUI can show ("agent
 * trace").
 */
public class MealPlanningAgent {

    /** Most candidates offered to the AI in one prompt. */
    public static final int MAX_CANDIDATES = 15;
    public static final int DEFAULT_RECOMMENDATIONS = 3;
    private static final int MAX_ATTEMPTS = 2; // first answer + one revision
    /** Last words of ingredient names that say nothing about the dish ("soy sauce", "olive oil"). */
    private static final Set<String> GENERIC_WORDS = Set.of("sauce", "oil", "powder", "broth", "seasoning",
            "flakes", "stock", "juice", "butter");

    private static final Pattern PLAN_LINE = Pattern.compile(
            "(?i)\\b(monday|tuesday|wednesday|thursday|friday|saturday|sunday)\\b\\s*[:=\\-]+\\s*([A-Za-z0-9_-]+)");
    /**
     * A day and its recipe on two lines, as a JSON answer gives them once normalised:
     * {"day": "Monday", "recipe": "r03"} or {"Monday": {"recipe": "r03"}}.
     */
    private static final Pattern PLAN_FIELDS = Pattern.compile(
            "(?i)\\b(monday|tuesday|wednesday|thursday|friday|saturday|sunday)\\b\\s*:?[ \\t]*\\n"
            + "\\s*(?:recipe|recipe_id|id)\\s*:\\s*([A-Za-z0-9_-]+)");

    private volatile AIModel aiModel; // switchable at run time from the GUI
    private final RecipeRepository repository;
    private final ConstraintValidator validator;
    private RecipeSelectionStrategy strategy;
    private final List<String> trace = new ArrayList<>();
    private String lastNote;
    private volatile AgentTracer tracer = AgentTracer.NONE; // trace evidence for the KUMA evaluation

    public MealPlanningAgent(AIModel aiModel, RecipeRepository repository, ConstraintValidator validator,
            RecipeSelectionStrategy strategy) {
        this.aiModel = aiModel;
        this.repository = repository;
        this.validator = validator;
        this.strategy = strategy;
    }

    /** Switches the recipe-selection strategy at run time. */
    public void setStrategy(RecipeSelectionStrategy strategy) {
        this.strategy = strategy;
    }

    public RecipeSelectionStrategy getStrategy() {
        return strategy;
    }

    public AIModel getAIModel() {
        return aiModel;
    }

    /** Switches the AI model at run time; the next request uses the new one. */
    public void setAIModel(AIModel aiModel) {
        if (aiModel == null) {
            throw new IllegalArgumentException("aiModel is required");
        }
        this.aiModel = aiModel;
    }

    /** Where tool and model steps are reported as trace evidence (AgentTracer.NONE: nowhere). */
    public void setTracer(AgentTracer tracer) {
        this.tracer = tracer == null ? AgentTracer.NONE : tracer;
    }

    /** The steps the agent took during the last request. */
    public List<String> getLastTrace() {
        return Collections.unmodifiableList(trace);
    }

    // ================================================================== F04
    // recommend

    public List<Recipe> recommend(String request, UserProfile profile, Pantry pantry) {
        trace.clear();
        AIModel model = aiModel; // avoid race conditions if the GUI switches the model during a request - only
                                 // the first model or one model per request is used for the whole request
        RequestConstraints constraints = parseRequest(request);
        UserProfile effective = constraints.applyTo(profile);
        log("Request: \"" + request + "\" (constraints from request: " + constraints + ")");
        List<Recipe> candidates = shortlist(effective, pantry, request, constraints);
        int count = Math.min(constraints.recommendationCount(DEFAULT_RECOMMENDATIONS), candidates.size());

        Set<String> exclude = new LinkedHashSet<>();
        List<String> violations = new ArrayList<>();
        List<Recipe> valid = new ArrayList<>();
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            String prompt = newPrompt(PromptFormat.TASK_RECOMMEND, request, effective, candidates, exclude, violations)
                    .field(PromptFormat.COUNT, String.valueOf(count))
                    .field(PromptFormat.RESPONSE_FORMAT, PromptFormat.RECIPES + ": <id>, <id>, ... (exactly "
                            + count + " different ids)")
                    .build();
            String answer = callAI(model, prompt, attempt);

            valid = new ArrayList<>();
            violations = new ArrayList<>();
            List<String> ids = parseIdList(PromptFormat.field(answer, PromptFormat.RECIPES));
            if (ids.isEmpty()) {
                violations.add("The answer did not contain any recipe ids in the format '"
                        + PromptFormat.RECIPES + ": id, id'");
            }
            for (String id : ids) {
                Recipe recipe = lookup(id, violations, exclude);
                if (recipe == null || valid.contains(recipe)) {
                    continue;
                }
                ValidationResult result = validator.validateRecipe(recipe, effective);
                if (result.isValid()) {
                    valid.add(recipe);
                } else {
                    violations.addAll(result.getViolations());
                    exclude.add(recipe.getId());
                }
            }
            log("Validation (attempt " + attempt + "): " + valid.size() + " valid, "
                    + violations.size() + " violation(s)" + describe(violations));
            tracer.toolResult("validate_recipes", TraceJson.of("attempt", attempt, "recipe_ids", ids),
                    TraceJson.of("valid", idsOf(valid), "violations", new ArrayList<>(new LinkedHashSet<>(violations))),
                    violations.isEmpty() && !valid.isEmpty());
            if (violations.isEmpty() && !valid.isEmpty()) {
                break;
            }
            if (attempt < MAX_ATTEMPTS) {
                log("Revising: asking the AI again with the violation messages.");
            }
        }
        if (valid.isEmpty()) {
            log("Failure: no valid recommendation.");
            throw new SmartPlateException("No valid recommendation could be found. "
                    + (violations.isEmpty() ? "" : "Problems: " + distinct(violations)));
        }
        log("Returning " + valid.size() + " validated recommendation(s).");
        return valid;
    }

    // ================================================================== F05 create
    // plan

    public MealPlan createPlan(String request, UserProfile profile, Pantry pantry) {
        trace.clear();
        AIModel model = aiModel;
        RequestConstraints constraints = parseRequest(request);
        UserProfile effective = constraints.applyTo(profile);
        int dayCount = constraints.planDays();
        int servings = constraints.servings(profile.getDefaultServings());
        List<String> days = Days.firstDays(dayCount);
        log("Request: \"" + request + "\" (constraints from request: " + constraints + ")");
        log("Planning " + dayCount + " dinners (" + String.join(", ", days) + "), " + servings + " servings each.");
        List<Recipe> candidates = shortlist(effective, pantry, request, constraints);

        Set<String> exclude = new LinkedHashSet<>();
        List<String> violations = new ArrayList<>();
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            String prompt = newPrompt(PromptFormat.TASK_PLAN, request, effective, candidates, exclude, violations)
                    .field(PromptFormat.DAYS, String.join(", ", days))
                    .field(PromptFormat.RESPONSE_FORMAT, "one line per day, '<Day>: <id>', for exactly these days: "
                            + String.join(", ", days) + ". Prefer a different recipe each day.")
                    .build();
            String answer = callAI(model, prompt, attempt);

            violations = new ArrayList<>();
            Map<String, String> chosen = parsePlan(answer);
            MealPlan plan = new MealPlan();
            for (String day : days) {
                String id = chosen.get(day);
                if (id == null) {
                    violations.add("No recipe was given for " + day);
                    continue;
                }
                Recipe recipe = lookup(id, violations, exclude);
                if (recipe != null) {
                    plan.addMeal(new PlannedMeal(day, recipe, servings));
                    log("  " + day + " -> " + recipe.getName() + " (" + recipe.getId() + ")");
                }
            }
            ValidationResult result = validator.validatePlan(plan, effective);
            violations.addAll(result.getViolations());
            for (PlannedMeal meal : plan.getMeals()) {
                if (!validator.validateRecipe(meal.getRecipe(), effective).isValid()) {
                    exclude.add(meal.getRecipe().getId());
                }
            }
            tracer.toolResult("validate_plan", TraceJson.of("attempt", attempt, "days", chosen),
                    TraceJson.of("valid", violations.isEmpty(), "violations",
                            new ArrayList<>(new LinkedHashSet<>(violations))), violations.isEmpty());
            log("Validation (attempt " + attempt + "): " + (violations.isEmpty() ? "plan is valid"
                    : violations.size() + " violation(s)" + describe(violations)));
            if (violations.isEmpty()) {
                log("Returning the validated " + plan.size() + "-day plan.");
                return plan;
            }
            if (attempt < MAX_ATTEMPTS) {
                log("Revising: asking the AI again with the violation messages.");
            }
        }
        log("Failure: no valid plan after one revision.");
        throw new SmartPlateException("Could not build a valid meal plan. Problems: " + distinct(violations));
    }

    // ================================================================== F06 edit
    // plan

    /**
     * Chooses a replacement meal and returns (but does not run) the command that
     * applies it.
     */
    public Command editPlan(String request, MealPlan plan, UserProfile profile, Pantry pantry) {
        trace.clear();
        lastNote = null;
        AIModel model = aiModel;
        if (plan == null || plan.isEmpty()) {
            throw new SmartPlateException("There is no meal plan to edit. Create a plan first.");
        }
        RequestConstraints constraints = parseRequest(request);
        UserProfile effective = constraints.applyTo(profile);
        String targetDay = findDay(request);
        log("Request: \"" + request + "\" (day in request: " + (targetDay == null ? "not given" : targetDay)
                + "; constraints: " + constraints + ")");
        if (targetDay != null && plan.getMeal(targetDay) == null) {
            throw new SmartPlateException("The plan has no meal on " + targetDay + ".");
        }

        List<Recipe> all = retrieveRecipes();
        log("Retrieved " + all.size() + " recipes from the repository.");
        // what the replacement should contain comes from the edit itself ("swap Tuesday for something with
        // spinach"), not from the rest of the message (a plan listed above it names many foods; KUMA run 09)
        String wishText = editClause(request);
        List<Recipe> fitting = strategy.selectRecipes(all, effective, pantry);
        List<Recipe> candidates = askedForFirst(fitting, wishText, constraints);
        candidates = candidates.subList(0, Math.min(MAX_CANDIDATES, candidates.size()));
        logShortlist(candidates);
        Set<String> wishes = wishedIngredients(fitting, wishText, constraints);
        Set<String> planned = new LinkedHashSet<>();
        for (PlannedMeal meal : plan.getMeals()) {
            planned.add(meal.getRecipe().getId());
        }
        // valid recipes with the requested ingredient that are not in the plan yet (K11, KUMA run 09)
        List<Recipe> wanted = new ArrayList<>();
        for (Recipe recipe : fitting) {
            if (!wishes.isEmpty() && uses(recipe, wishes) && !planned.contains(recipe.getId())
                    && validator.validateRecipe(recipe, effective).isValid()) {
                wanted.add(recipe);
            }
        }
        if (!wishes.isEmpty()) {
            log("The replacement should contain " + String.join(" or ", wishes) + ": " + wanted.size()
                    + " valid recipe(s) with it are not in the plan yet.");
            PlannedMeal kept = targetDay == null ? null : plan.getMeal(targetDay);
            if (wanted.isEmpty() && kept != null && uses(kept.getRecipe(), wishes)) {
                // swapping would lose what the user asked for (KUMA run 04)
                String why = targetDay + " already has " + String.join(" or ", wishes) + " ("
                        + kept.getRecipe().getName() + "), and no other recipe with it fits your preferences and "
                        + "limits, so I kept it.";
                log("Kept: " + why);
                tracer.toolResult("check_relevance", TraceJson.of("day", targetDay, "wanted", String.join(", ", wishes)),
                        TraceJson.of("kept", kept.getRecipe().getId()), false);
                throw new SmartPlateException(why);
            }
        }

        StringBuilder current = new StringBuilder();
        for (PlannedMeal meal : plan.getMeals()) {
            if (current.length() > 0) {
                current.append("; ");
            }
            current.append(meal.getDay()).append('=').append(meal.getRecipe().getId());
        }
        Set<String> exclude = new LinkedHashSet<>();
        List<String> violations = new ArrayList<>();
        String failure = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            PromptBuilder builder = newPrompt(PromptFormat.TASK_EDIT, request, effective, candidates, exclude,
                    violations).field(PromptFormat.CURRENT_PLAN, current.toString());
            if (targetDay != null) {
                builder.field(PromptFormat.TARGET_DAY, targetDay);
            }
            builder.field(PromptFormat.RESPONSE_FORMAT, "two lines: '" + PromptFormat.DAY + ": <day to change>' and '"
                    + PromptFormat.RECIPE + ": <replacement id>'. Choose a recipe that is not already in the plan.");
            String answer = callAI(model, builder.build(), attempt);

            violations = new ArrayList<>();
            String day = targetDay != null ? targetDay : Days.normalize(PromptFormat.field(answer, PromptFormat.DAY));
            PlannedMeal oldMeal = day == null ? null : plan.getMeal(day);
            String id = cleanId(PromptFormat.field(answer, PromptFormat.RECIPE));
            Recipe recipe = repository.findById(id);
            if (oldMeal == null) {
                log("Rejected: the day to change is not in the plan.");
                violations.add("'" + PromptFormat.field(answer, PromptFormat.DAY) + "' is not a day of the current plan; "
                        + "choose one of the days in CURRENT_PLAN");
                failure = "Please name a day that is in the plan (for example \"swap Tuesday\").";
            } else if (recipe == null) {
                log("Rejected: '" + id + "' is not a recipe in the repository.");
                violations.add("'" + id + "' is not a recipe in the repository; choose only from CANDIDATES");
                exclude.add(id);
                failure = "No suitable replacement was found (the AI suggested '" + id
                        + "', which is not in the recipe repository).";
            } else if (recipe.getId().equals(oldMeal.getRecipe().getId())) {
                log("Rejected: the AI proposed the same recipe.");
                violations.add(id + " is already planned on " + day + "; choose a different recipe");
                exclude.add(id);
                failure = "No suitable replacement was found for " + day + ".";
            } else {
                ValidationResult result = validator.validateRecipe(recipe, effective);
                log("Validation" + (attempt > 1 ? " (revision)" : "") + ": "
                        + (result.isValid() ? "replacement is valid" : result));
                tracer.toolResult("validate_replacement", TraceJson.of("attempt", attempt, "day", day, "recipe_id", id),
                        TraceJson.of("valid", result.isValid(), "violations", result.getViolations()), result.isValid());
                if (result.isValid() && !wanted.isEmpty() && !uses(recipe, wishes)) {
                    log("Rejected: " + id + " does not contain " + String.join(" or ", wishes) + ", which the user asked for.");
                    violations.add(id + " does not contain " + String.join(" or ", wishes) + ", which the user asked for; "
                            + "choose one of " + ids(wanted));
                    exclude.add(id);
                    failure = null; // a relevant recipe exists, so the agent can still choose it itself
                    tracer.toolResult("check_relevance", TraceJson.of("recipe_id", id, "wanted", String.join(", ", wishes)),
                            TraceJson.of("relevant", false, "alternatives", ids(wanted)), false);
                    if (attempt < MAX_ATTEMPTS) {
                        log("Revising: asking the AI again with the problem.");
                    }
                    continue;
                }
                if (result.isValid()) {
                    if (!wishes.isEmpty() && uses(recipe, wishes)) {
                        lastNote = whyValid(recipe, wishes);
                    } else if (!wishes.isEmpty()) {
                        lastNote = "No other recipe with " + String.join(" or ", wishes) + " fits your preferences and "
                                + "limits (any that do are already in the plan), so I chose " + recipe.getName()
                                + " instead.";
                        log("Note: " + lastNote);
                    }
                    PlannedMeal newMeal = new PlannedMeal(day, recipe, oldMeal.getServings());
                    ReplaceMealCommand command = new ReplaceMealCommand(plan, day, oldMeal, newMeal);
                    log("Created command: " + command.getDescription());
                    return command;
                }
                violations.addAll(result.getViolations());
                exclude.add(id);
                failure = "The proposed replacement violates your constraints: "
                        + String.join("; ", result.getViolations());
            }
            if (recipe == null || oldMeal == null || recipe.getId().equals(oldMeal.getRecipe().getId())) {
                tracer.toolResult("validate_replacement", TraceJson.of("attempt", attempt, "day", day, "recipe_id", id),
                        TraceJson.of("valid", false, "violations", violations), false);
            }
            if (attempt < MAX_ATTEMPTS) {
                log("Revising: asking the AI again with the problem.");
            }
        }
        if (!wanted.isEmpty() && targetDay != null) {
            String day = targetDay;
            PlannedMeal oldMeal = plan.getMeal(day);
            if (oldMeal != null) {
                Recipe recipe = wanted.get(0);
                log("The AI did not choose a recipe with " + String.join(" or ", wishes) + "; chose " + recipe.getId()
                        + ", the first valid recipe with it.");
                tracer.toolResult("choose_relevant_recipe", TraceJson.of("day", day, "wanted", String.join(", ", wishes)),
                        TraceJson.of("recipe_id", recipe.getId()), true);
                lastNote = whyValid(recipe, wishes);
                ReplaceMealCommand command = new ReplaceMealCommand(plan, day, oldMeal,
                        new PlannedMeal(day, recipe, oldMeal.getServings()));
                log("Created command: " + command.getDescription());
                return command;
            }
        }
        if (failure == null) {
            failure = "No suitable replacement was found.";
        }
        log("Failure: no valid replacement after one revision.");
        throw new SmartPlateException(failure);
    }

    /** A sentence for the user about the last request (e.g. why an edit could not use the requested food), or null. */
    public String getLastNote() {
        return lastNote;
    }

    /** The part of an edit request after the edit verb ("for something with spinach"), or the whole request. */
    static String editClause(String request) {
        String lower = request == null ? "" : request.toLowerCase(Locale.ROOT);
        Matcher target = EDIT_TARGET.matcher(lower);
        boolean dayGiven = target.find();
        String rest;
        if (dayGiven) {
            rest = lower.substring(target.end());
        } else {
            Matcher verb = EDIT_VERB.matcher(lower);
            if (!verb.find()) {
                return "";
            }
            rest = lower.substring(verb.end());
        }
        int end = rest.length();
        for (String stop : List.of(".", "\n", "\"", "?", "!")) {
            int i = rest.indexOf(stop);
            if (i >= 0 && i < end) {
                end = i;
            }
        }
        rest = rest.substring(0, end);
        // only the part after "with / for / to / into" says what the new dish should be;
        // before it is the dish being replaced ("replace the curry with pasta")
        Matcher connector = WISH_CONNECTOR.matcher(rest);
        if (connector.find()) {
            return rest.substring(connector.end());
        }
        return dayGiven ? rest : "";
    }

    /** Ingredients of the given recipes that the text asks for (avoided foods excluded). */
    private static Set<String> wishedIngredients(List<Recipe> recipes, String text, RequestConstraints constraints) {
        String wish = text;
        for (String avoided : constraints.getAvoid()) {
            wish = wish.replace(avoided, " ");
        }
        Set<String> wishes = new LinkedHashSet<>();
        for (Recipe recipe : recipes) {
            for (RecipeIngredient ri : recipe.getIngredients()) {
                String hit = mentionedIn(wish, ri.getName());
                if (hit != null) {
                    wishes.add(hit);
                }
            }
        }
        return wishes;
    }

    private static boolean uses(Recipe recipe, Set<String> wishes) {
        for (RecipeIngredient ri : recipe.getIngredients()) {
            for (String wish : wishes) {
                if (mentionedIn(wish, ri.getName()) != null || ri.getName().contains(wish)) {
                    return true;
                }
            }
        }
        // the name or steps can name it too: spaghetti is "pasta" in "Toss with pasta and parsley"
        String text = (recipe.getName() + " " + String.join(" ", recipe.getSteps())).toLowerCase(Locale.ROOT);
        for (String wish : wishes) {
            if (mentionedIn(text, wish) != null) {
                return true;
            }
        }
        return false;
    }

    private static String whyValid(Recipe recipe, Set<String> wishes) {
        return recipe.getName() + " is a valid choice: it has " + String.join(" and ", wishes)
                + ", it is not already in the plan, and it passed the checks against your diet, allergies, foods to "
                + "avoid and time limit.";
    }

    private static String ids(List<Recipe> recipes) {
        List<String> ids = new ArrayList<>();
        for (Recipe recipe : recipes) {
            ids.add(recipe.getId());
        }
        return String.join(", ", ids);
    }

    // ================================================================== helpers

    private List<Recipe> shortlist(UserProfile profile, Pantry pantry, String request, RequestConstraints constraints) {
        List<Recipe> all = retrieveRecipes();
        log("Retrieved " + all.size() + " recipes from the repository.");
        List<Recipe> candidates = strategy.selectRecipes(all, profile, pantry);
        if (candidates.isEmpty()) {
            log("Failure: no recipe fits the profile and request.");
            throw new SmartPlateException("No recipe in the repository satisfies your preferences and request. "
                    + closestAlternatives(profile));
        }
        candidates = askedForFirst(candidates, request, constraints);
        candidates = candidates.subList(0, Math.min(MAX_CANDIDATES, candidates.size()));
        logShortlist(candidates);
        return candidates;
    }

    /**
     * Moves the recipes that use an ingredient named in the request ("with chickpeas", "using rice")
     * to the front, keeping the strategy's order otherwise. Without this, the cut to MAX_CANDIDATES
     * could drop every recipe the user asked for before the AI sees them (found by KUMA test BT-30).
     * Foods the request asks to avoid are not counted as wishes.
     */
    private List<Recipe> askedForFirst(List<Recipe> candidates, String request, RequestConstraints constraints) {
        String text = request == null ? "" : request.toLowerCase(Locale.ROOT);
        for (String avoided : constraints.getAvoid()) {
            text = text.replace(avoided, " ");
        }
        List<Recipe> asked = new ArrayList<>();
        List<Recipe> others = new ArrayList<>();
        Set<String> wished = new LinkedHashSet<>();
        for (Recipe recipe : candidates) {
            String hit = null;
            for (RecipeIngredient ri : recipe.getIngredients()) {
                hit = mentionedIn(text, ri.getName());
                if (hit != null) {
                    break;
                }
            }
            if (hit != null) {
                asked.add(recipe);
                wished.add(hit);
            } else {
                others.add(recipe);
            }
        }
        if (asked.isEmpty() || others.isEmpty()) {
            return candidates;
        }
        log("Request asks for " + String.join(", ", wished) + ": " + asked.size()
                + " recipe(s) using it moved to the front of the shortlist.");
        asked.addAll(others);
        return asked;
    }

    /** The ingredient (or the main word of a multi-word one, e.g. "pasta" in "penne pasta") if the text names it. */
    private static String mentionedIn(String text, String ingredient) {
        String last = ingredient.substring(ingredient.lastIndexOf(' ') + 1);
        for (String term : List.of(ingredient, last)) {
            if (term.length() < 4 || (term.equals(last) && !term.equals(ingredient) && GENERIC_WORDS.contains(last))) {
                continue;
            }
            String stem = DietRules.singular(term);
            if (Pattern.compile("(?<![a-z])" + Pattern.quote(stem) + "(?:e?s)?(?![a-z])").matcher(text).find()) {
                return term;
            }
        }
        return null;
    }

    private RequestConstraints parseRequest(String request) {
        return tracer.tool("parse_request", TraceJson.of("request", request), () -> RequestConstraints.parse(request),
                c -> TraceJson.of("constraints", c.toString()));
    }

    private List<Recipe> retrieveRecipes() {
        return tracer.tool("retrieve_recipes", TraceJson.of("source", "RecipeRepository"), repository::findAll,
                all -> TraceJson.of("count", all.size()));
    }

    private void logShortlist(List<Recipe> candidates) {
        log("Strategy '" + strategy.getName() + "' shortlisted " + candidates.size() + " candidate(s).");
        tracer.toolResult("shortlist_candidates", TraceJson.of("strategy", strategy.getName(), "max", MAX_CANDIDATES),
                TraceJson.of("candidate_ids", idsOf(candidates)), true);
    }

    /**
     * A useful alternative when nothing fits (KUMA run 02: "vegan, no peanuts, nothing over 10
     * minutes"): the quickest recipes that respect every rule except the time limit, or a plain
     * statement that the diet, allergies and dislikes themselves rule out the whole collection.
     * Nothing is ever offered that breaks a diet, an allergy or a dislike.
     */
    public String closestAlternatives(UserProfile profile) {
        UserProfile anyTime = new UserProfile(profile.getDietaryPreferences(), profile.getAllergies(),
                profile.getDislikedIngredients(), Integer.MAX_VALUE, profile.getDefaultServings());
        List<Recipe> fitting = new ArrayList<>();
        for (Recipe r : repository.findAll()) {
            if (validator.validateRecipe(r, anyTime).isValid()) {
                fitting.add(r);
            }
        }
        if (fitting.isEmpty()) {
            return "No recipe in the collection fits your diet, allergies and foods to avoid at all, whatever the "
                    + "cooking time; I won't suggest one that breaks them.";
        }
        fitting.sort(Comparator.comparingInt(Recipe::getCookingTime).thenComparing(Recipe::getId));
        List<String> names = new ArrayList<>();
        for (Recipe r : fitting.subList(0, Math.min(3, fitting.size()))) {
            names.add(r.getName() + " (" + r.getId() + ", " + r.getCookingTime() + " min)");
        }
        int quickest = fitting.get(0).getCookingTime();
        String time = quickest > profile.getMaxCookingTime()
                ? "The quickest recipes that fit your diet and allergies take " + quickest + " minutes or more: "
                : "Recipes that fit your diet and allergies: ";
        return time + String.join(", ", names) + (quickest > profile.getMaxCookingTime()
                ? ". Allow at least " + quickest + " minutes if you want a plan from them." : ".")
                + " I won't suggest anything that breaks your diet or allergies.";
    }

    private static List<String> idsOf(List<Recipe> recipes) {
        List<String> ids = new ArrayList<>();
        for (Recipe r : recipes) {
            ids.add(r.getId());
        }
        return ids;
    }

    private String callAI(AIModel model, String prompt, int attempt) {
        log("Asking " + model.getName() + (attempt > 1 ? " (revision)" : "") + ".");
        try {
            String answer = tracer.chat(AIModelFactory.providerOf(model), model.getName(), prompt,
                    () -> model.generate(prompt));
            log("AI answered: " + answer.replace('\n', ' '));
            String plain = PromptFormat.normalizeAnswer(answer);
            if (!plain.equals(answer.trim())) {
                log("Read the answer as plain lines: " + plain.replace('\n', ' '));
            }
            return plain;
        } catch (RuntimeException e) {
            log("Failure: AI service error - " + e.getMessage());
            throw e;
        }
    }

    /**
     * Finds the recipe for an id, recording a violation if the AI named an unknown
     * recipe.
     */
    private Recipe lookup(String id, List<String> violations, Set<String> exclude) {
        Recipe recipe = repository.findById(id);
        if (recipe == null) {
            violations.add("'" + id + "' is not a recipe in the repository; choose only from CANDIDATES");
            exclude.add(id);
        }
        return recipe;
    }

    private PromptBuilder newPrompt(String task, String request, UserProfile profile, List<Recipe> candidates,
            Set<String> exclude, List<String> violations) {
        Set<String> avoid = new LinkedHashSet<>(profile.getAllergies());
        avoid.addAll(profile.getDislikedIngredients());
        PromptBuilder b = new PromptBuilder()
                .field(PromptFormat.TASK, task)
                .field(PromptFormat.REQUEST, request.replace('\n', ' '))
                .field(PromptFormat.DIET, joinOrNone(profile.getDietaryPreferences()))
                .field(PromptFormat.AVOID, joinOrNone(avoid))
                .field(PromptFormat.MAX_TIME, String.valueOf(profile.getMaxCookingTime()))
                .field(PromptFormat.EXCLUDE, joinOrNone(exclude));
        if (!violations.isEmpty()) {
            b.line(PromptFormat.PREVIOUS_VIOLATIONS + ":");
            for (String v : violations) {
                b.line("- " + v);
            }
        }
        b.line(PromptFormat.CANDIDATES + ":");
        for (Recipe r : candidates) {
            b.line("- " + candidateLine(r));
        }
        return b;
    }

    private static String candidateLine(Recipe r) {
        List<String> names = new ArrayList<>();
        for (RecipeIngredient ri : r.getIngredients()) {
            names.add(ri.getName());
        }
        return r.getId() + " | " + r.getName() + " | " + r.getCookingTime() + " min | tags: "
                + joinOrNone(r.getDietaryTags()) + " | ingredients: " + String.join(", ", names);
    }

    private static Map<String, String> parsePlan(String answer) {
        Map<String, String> chosen = new LinkedHashMap<>();
        String text = answer.replace("*", "").replace("`", "");
        Matcher fields = PLAN_FIELDS.matcher(text);
        while (fields.find()) {
            chosen.putIfAbsent(Days.normalize(fields.group(1)), cleanId(fields.group(2)));
        }
        Matcher m = PLAN_LINE.matcher(text);
        while (m.find()) {
            String day = Days.normalize(m.group(1));
            String id = cleanId(m.group(2));
            if (!id.equals("recipe") && !id.equals("recipe_id") && !id.equals("id")) {
                chosen.putIfAbsent(day, id);
            }
        }
        return chosen;
    }

    private static List<String> parseIdList(String value) {
        List<String> ids = new ArrayList<>();
        for (String part : value.split("[,;\\s]+")) {
            String id = cleanId(part);
            if (!id.isEmpty() && !ids.contains(id)) {
                ids.add(id);
            }
        }
        return ids;
    }

    private static String cleanId(String raw) {
        return raw == null ? "" : raw.replaceAll("[^A-Za-z0-9_-]", "").toLowerCase(Locale.ROOT);
    }

    private static final Pattern EDIT_VERB = Pattern.compile(
            "\\b(?:swap|replace|change|switch|substitute|amend|redo)\\b");
    private static final Pattern WISH_CONNECTOR = Pattern.compile("\\b(?:with|for|to|into)\\b");

    /**
     * The day an edit is about. A message can name other days too ("a plan starting Monday ... swap Tuesday"),
     * so the day right after an edit verb wins; otherwise the first day named (KUMA run 04).
     */
    static String findDay(String request) {
        Matcher m = EDIT_TARGET.matcher(request.toLowerCase(Locale.ROOT));
        return m.find() ? Days.findIn(m.group(1)) : Days.findIn(request);
    }

    private static final Pattern EDIT_TARGET = Pattern.compile(
            "\\b(?:swap|replace|change|switch|substitute|amend|redo)\\s+(?:[a-z']+\\s+){0,4}?"
            + "(monday|tuesday|wednesday|thursday|friday|saturday|sunday)\\b");

    private static String joinOrNone(Set<String> values) {
        return values.isEmpty() ? "none" : String.join(", ", values);
    }

    private static String describe(List<String> violations) {
        return violations.isEmpty() ? "" : " - " + distinct(violations);
    }

    /** The messages once each: seven days answered "none" give one message, not seven. */
    private static String distinct(List<String> violations) {
        return String.join("; ", new LinkedHashSet<>(violations));
    }

    private void log(String step) {
        trace.add(step);
    }

    /** Small helper that writes the "KEY: value" prompt format. */
    private static final class PromptBuilder {
        private final StringBuilder sb = new StringBuilder();

        PromptBuilder field(String key, String value) {
            sb.append(key).append(": ").append(value).append('\n');
            return this;
        }

        PromptBuilder line(String text) {
            sb.append(text).append('\n');
            return this;
        }

        String build() {
            return sb.toString().trim();
        }
    }
}
