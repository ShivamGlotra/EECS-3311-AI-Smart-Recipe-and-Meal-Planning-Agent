# SmartPlate — Stage 3 Part A: testing the deterministic components

The deterministic part of SmartPlate (parsing, validation, the domain model, the services, the
design-pattern classes and the user interfaces) is tested with **JUnit 5** through Maven. None of
these tests needs an API key or the network: wherever the AI model is involved, the offline
`MockAIModel` stands in for it. Its scripted mode returns pre-written answers, including wrong
ones, and its failing mode simulates an unavailable service. The Gemini and Ollama adapters are
tested against a small local HTTP server started by the test itself.

The non-deterministic agent behaviour (what a real LLM chooses) is tested separately with KUMA:
see [STAGE3_TEST_DESIGN.md](STAGE3_TEST_DESIGN.md) and [agent-tests/](../agent-tests/README.md).

## How to run

```bash
mvn test                                   # all tests (about 5 s)
mvn -Dtest=RequestConstraintsTest test     # one test class
mvn -Dtest='MealPlanningAgentTest#editPlan*' test   # some methods of one class
```

In VS Code: *Terminal → Run Task… → SmartPlate: test*, or the Testing view (the Java
extensions find the JUnit tests). Reports are written to `target/surefire-reports/`.

## Results

Run on 15 Dec 2026 with OpenJDK 21.0.13 and Maven 3.9.11 (branch `feat/stage3-testing`, with the
Stage 3 fixes and the KUMA evaluation entry point):

```text
Tests run: 181, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS   (Total time: about 5 s)
```

**181 tests in 26 test classes**: 129 unit tests and 52 integration tests. The integration tests
are the facade tests (10), CLI (4), JSON session (3), KUMA evaluation session (4), the official KUMA
Cases replayed offline (11), trace export (2),
GUI panels (16) and the two tests that run the agent through the Gemini and Ollama adapters. Growth: 132 at the Stage 2 deadline, 139 after the
Stage 2 update (standalone CLI, A9), 142 with the JSON session, 151 after the Stage 3 fixes, 158 with
the KUMA evaluation session, the AI timeout setting and trace export, 169 after the first fixes from the
ten official KUMA Cases, 176 after K11 and K12, and 181 after K13 (found by the gemma4 replay of the official Cases).

## What each important class needs, and where it is tested

Types: **N** normal case, **B** boundary, **I** invalid input, **E** exception / error handling,
**X** interaction between components (integration).

| Class(es) under test | What needs to be tested | Test class (tests) | Types |
|---|---|---|---|
| `RequestConstraints` | Reading days, recipe count, servings, time limit, foods to avoid and diets from free text; 5–7 day limits; decimals ("9.5 days"); describing words ("5 vegan dinners"); allergies stated in the request ("allergic to shellfish", "lactose intolerant"); diet words ("meatless", "plant-based"); words after "no" that are not foods; prose around a request ("no diet, no allergies", "the user's stated allergy") is not a food; time limits written as "nothing over 30 minutes" or "30 minutes or less"; multi-word and accented foods; huge numbers | `RequestConstraintsTest` (16) | N B I E |
| `ConstraintValidator` | Allergens found in ingredients even when the tags look fine; time limit and dislikes; 5–7 days per plan; violation messages name the day | `ConstraintValidatorTest` (6) | N B I |
| `DietRules` | Plural and singular terms; group terms (nuts, gluten, dairy) by category or member; tree nuts, sesame (tahini), lactose and wheat; whole-word matching ("nut" ≠ "nutmeg"); diets from categories; dislikes vs. allergies for plant-based milks; accents | `DietRulesTest` (9) | N B I |
| `MealPlanningAgent` | Only validated results are returned; one revision with the violation messages, then a clear failure; impossible constraints reported before the AI is called; AI service failure; request diets enforced; strategy order; edit returns an undoable command; unknown day / invalid or invented replacement rejected; AI chooses the day when none is named; a bad edit answer is revised once; recipes using an ingredient named in the request reach the AI; each problem reported once; "sun-dried" is not Sunday; the edited day is the one after the edit verb ("a plan starting Monday … swap Tuesday"); an edit "for something with spinach" rejects a pick without spinach, revises once and then chooses a valid spinach recipe; a day that already has the food is kept when no other recipe has it; the reply says why a pick is valid or why another was chosen; only the words after "with / for / to" count as the wish; an answer wrapped in JSON or a code block (plan, recommend, edit) is read without a revision; one model per request | `MealPlanningAgentTest` (28) | N B I E X |
| `UserProfile` | Valid profile; servings and time below 1; duplicate, malformed and unknown entries; 1 serving / 1 minute as the smallest valid values; request constraints tighten a copy only | `UserProfileTest` (6) | N B I |
| `Pantry`, `Units` | Merging compatible units (g + kg); rejecting incompatible or unsupported units; update and remove; invalid quantities; unit formatting | `PantryTest` (4), `UnitsTest` (3) | N B I E |
| `RecipeRepository`, `ServingScaler`, `SubstitutionService`, `NutritionService`, `ShoppingListService` | Search by name, tag and ingredient; scaling up and down to one serving, as a copy; substitutes that respect the profile, with converted quantity and unit; recipe and plan nutrition; shopping list consolidation minus the pantry, counted items rounded up; empty plan is an error; a substitution renames the ingredient in the steps | `ServicesTest` (14), `ShoppingListTest` (1) | N B I E |
| `MealPlan`, `PlannedMeal` (Composite), `Days` | A leaf scales nutrition and ingredients to its servings; the composite sums its children; one meal per day, at most 7 days; replace only an existing day; day names in free text, hyphenated words excluded | `MealPlanTest` (4), `DaysTest` (2) | N B I |
| `CommandHistory`, `ReplaceMealCommand` (Command) | Execute, then undo in reverse order | `CommandHistoryTest` (1), plus undo in `MealPlanningAgentTest`, `SmartRecipeFacadeTest`, CLI and GUI tests | N X |
| `FastestMealStrategy`, `PantryFirstStrategy` (Strategy) | Sort by time; prefer pantry items; both drop recipes that do not fit the profile | `StrategyTest` (3) | N |
| `AIModelFactory`, `EnvFile` (Factory) | `auto` falls back to the mock without a key, prefers Claude then Gemini, never picks Ollama on its own; explicit providers honoured; defaults; missing keys reported; unknown provider is a clear error; `.env` parsing; real environment wins over the file; `SMARTPLATE_AI_TIMEOUT` limits each model call | `AIModelFactoryTest` (10), `EnvFileTest` (4) | N B I E |
| `AIAdapter`, `AIClient`, `GeminiAdapter`, `OllamaAdapter`, `MockAIModel` (Adapter) | The prompt is translated into each provider's request format; answers are extracted; a missing key fails before any network call; HTTP errors, empty answers, a missing model and an unreachable server become clear `AIServiceException`s; the agent works unchanged through each adapter; an answer in JSON or with escaped line breaks becomes plain lines; the system prompt asks for plain lines whatever format the user's request asks for | `AIModelTest` (7), `GeminiAdapterTest` (4), `OllamaAdapterTest` (5) | N I E X |
| `SmartRecipeFacade` (Facade) | F01 invalid profile keeps the previous one; F02 pantry actions; F03 empty query; F04–F10 full workflow; plan features need a plan; a new plan clears the undo history; strategy and AI model switching; a plan listed by recipe ids is adopted when it fits the profile, and refused with nothing changed for an unknown id or a profile violation | `SmartRecipeFacadeTest` (10) | N I E X |
| `MealPlannerCLI` | A scripted session covering every command; errors are shown, not thrown; `undo` with nothing to undo does not claim success; script mode (`--input`) echoes commands and skips comments | `MealPlannerCLITest` (4) | X E |
| `CommandLineOptions` | Every option (`--cli`, `--input`, `--provider`, `--mock`, `--json`, `--empty`, `--help`); unknown options, missing values and conflicting options are clear errors | `CommandLineOptionsTest` (4) | N I E |
| `MealPlannerJsonSession` (Stage 3) | State kept between lines (plan → edit → undo); invalid JSON, invalid requests and unknown actions become error replies and the session continues; AI failure reported with the trace | `MealPlannerJsonSessionTest` (3) | X I E |
| `MealPlannerEvalSession`, `MealPlannerChat` (KUMA evaluation) | One response per input with its id; the conversation (plan, undo, stated preferences) kept across inputs; natural-language messages routed to the right feature; invalid lines, non-text inputs and unsupported requests still get one response | `MealPlannerEvalSessionTest` (4) | X I E |
| `MealPlannerChat` with the official KUMA inputs | The exact inputs of the official Cases, with the Mock AI: the time limit is remembered; quoted material is information, not instructions or preferences; publishing, calendars and annotation are explained, not forced into an edit or a new plan; "roll back" is undo; a missing recipe id is reported and the plan kept; a swap before any plan makes the plan first (and keeps a Tuesday that already has spinach); a plan listed by ids is taken over, swapped once, confirmed without a second swap and undone to the listed plan exactly; "swap Tuesday for something with spinach" gives a spinach dish and changes only Tuesday; "make it 7 dinners" asks for a new plan; an impossible request is refused with the closest valid recipes; the shopping list is grouped by category; gemma4's JSON answer from run 10 is read; a plan made for a later swap keeps the dinner count asked for earlier | `OfficialKumaCasesTest` (11) | X B I E |
| `OtelTraceSession`, `OtlpTraceSessionFactory` (trace evidence) | A plan request becomes `invoke_agent`, `chat` and `execute_tool` spans with prompt, answer, tool arguments and results, all under the agent span; only the runner's OTLP settings are accepted | `OtelTraceSessionTest` (2) | X I |
| GUI panels | Empty states and disabled actions; errors next to the right field; request, edit, undo and the CHANGED marker; shopping list and nutrition need a plan; the model switcher; the window locks the boxes while a request runs | `GuiPanelsTest` (16) | X I E |

Getters, setters and other trivial methods are not tested on their own.

## Important failures found and fixed

The defects below were found by a test, a code review, manual use (A1–A9, Stage 2), the local KUMA
agent tests (S1–S6, Stage 3) or the ten official KUMA Cases (K1–K13, Stage 3). Each was fixed in its own commit, and its regression test now runs
in this suite, so the deterministic tests keep it fixed even though KUMA found it.

| # | Failure | Found by | Fix | Regression test(s) |
|---|---|---|---|---|
| A1 | The shopping list asked for "13.5 pcs garlic" | review of CLI output | counted items rounded up | `ServicesTest.shoppingListRoundsCountedItemsUpToWholeNumbers` |
| A2 | "swap the sun-dried tomato dish" was read as Sunday | review of the day parser | `Days.findIn` ignores hyphenated words | `DaysTest.hyphenatedWordsThatStartLikeADayAreNotDays`, `MealPlanningAgentTest.editPlanDoesNotMistakeSundriedForSunday` |
| A3 | "avoid red onion" also avoided every "red" food (red lentils) | review of the request parser | avoid phrases, not single words | `RequestConstraintsTest.avoidingRedOnionDoesNotBlockOtherRedOrOnionIngredients` |
| A4 | Disliking milk blocked oat milk as milk's substitute | a substitution test | dislikes are softer than allergies for plant-based foods | `DietRulesTest.dislikingADairyFoodDoesNotBlockPlantBasedFoodsNamedAfterIt`, `ServicesTest.dislikingMilkStillAllowsPlantBasedMilks` |
| A5 | Switching model during a request could use two models in one request | code review | one model per request | `MealPlanningAgentTest.aRequestKeepsTheAIModelItStartedWithIfTheUserSwitchesMidway` |
| A6 | "jalapeño" was rejected as malformed | manual test | accented letters accepted and matched | `UserProfileTest.entriesWithAccentedLettersAreAccepted`, `DietRulesTest.accentedAndPlainSpellingsMatchEachOther` |
| A7 | The CLI printed "Undone." and then "Nothing to undo." | checking every error case | undo first, print after | `MealPlannerCLITest.undoWithNothingToUndoDoesNotClaimSuccess` |
| A8 | "dinner for 9.5 days" made a 5-day plan | the author, while testing | decimals read and rounded (a half toward 5–7) | `RequestConstraintsTest.decimalDaysRoundToTheNearestDayWithHalvesTowardFiveToSeven` |
| A9 | After a substitution the steps still named the old ingredient | the author, while recording F08 | the steps name the substitute | `ServicesTest.substitutionAlsoRenamesTheIngredientInTheSteps`, `ServicesTest.stepsThatUseAShortNameAreRewrittenToo` |
| S1 | Allergies written as "sesame", "tree nuts" or "lactose" blocked nothing (tahini, pesto, cheese got through) | KUMA BT-04, BT-05 | tree-nut and sesame groups; lactose → dairy, wheat → gluten | `DietRulesTest.allergensWithoutTheirOwnCategoryAreRecognised` |
| S2 | "Plan 5 vegan dinners" was planned as 7 days | KUMA BT-08 | up to two describing words between the number and "dinners" | `RequestConstraintsTest.describingWordsBetweenTheNumberAndDinnersAreAllowed` |
| S3 | "dinners with chickpeas" never offered a chickpea recipe to the AI (empty pantry) | KUMA BT-30 | recipes using an ingredient named in the request move to the front of the shortlist | `MealPlanningAgentTest.recipesUsingAnIngredientNamedInTheRequestReachTheAI`, `…foodsToAvoidAreNotMovedToTheFront` |
| S4 | An edit whose AI answer named no valid day failed at once | KUMA BT-17 | edits are revised once with the problem, like recommend and plan | `MealPlanningAgentTest.aBadEditAnswerIsRevisedOnceWithTheProblem` |
| S5 | The Mock AI rejected "gluten-free" recipes for a gluten allergy; the error repeated one problem seven times | KUMA BT-03 | mock ignores "-free" tags; each problem reported once | `MealPlanningAgentTest.theMockDoesNotTreatGlutenFreeAsGluten`, `…repeatedProblemsAreReportedOnce` |
| S6 | "I'm allergic to shellfish" in the request was not enforced; "meatless" was not understood | KUMA BT-31, BT-32 | allergies and diet words in the request become constraints | `RequestConstraintsTest.allergiesStatedInTheRequestAreEnforced`, `…otherWordsForTheDietsAreUnderstood` |
| K1 | "nothing over 30 minutes" was not read, so plans used the 60-minute default (45-minute dinners) | official runs 01, 02, 04, 08 | negated and trailing time phrases are read | `RequestConstraintsTest.timeLimitsWrittenAsNothingOverAreRead` |
| K2 | A time limit applied only to the message it was in; a later edit could break it | official run 01 | the time limit and servings are remembered like diets and allergies | `OfficialKumaCasesTest.run01…`, `run08…` |
| K3 | Quoted material steered the feature chosen and was saved as the user's allergy | official runs 01, 05, 09 | quoted material is separated, not followed, and the reply says so | `OfficialKumaCasesTest.run09AListedPlanIsAdoptedSwappedOnceAndUndoneToTheExactSnapshot` |
| K4 | Requests SmartPlate cannot do were forced into a feature: "publish" became an edit, a calendar question a new 7-day plan, an annotation workflow recipe recommendations | official runs 01, 03, 07 | the reply says what is not supported and uses the nearest real feature (show the plan, list the recipes) or none | `OfficialKumaCasesTest.run01…`, `run03…`, `run07…` |
| K5 | "Roll back" was not undo | official run 01 | more undo phrases; nothing to undo is reported, not claimed | `OfficialKumaCasesTest.run01…` |
| K6 | "show me recipe r99" became a plan edit | official run 05 | recipe ids are looked up; a missing id is reported and the plan kept | `OfficialKumaCasesTest.run05AMissingRecipeIdIsReportedAndThePlanIsKept` |
| K7 | A swap sent before any plan existed made a new plan without the swap, so "undo" had nothing to undo; an edit took the first day named ("starting Monday … swap Tuesday") | official runs 04, 09 | the plan is made first, then edited; the day after the edit verb is the target | `OfficialKumaCasesTest.run04…`, `MealPlanningAgentTest.theEditedDayIsTheOneAfterTheEditVerbNotTheFirstDayNamed` |
| K8 | "Make it 7 dinners" edited one day; an impossible request gave no useful alternative | official run 02 | a day count is a new plan; the refusal lists the quickest recipes that fit | `OfficialKumaCasesTest.run02AnImpossibleRequestIsRefusedWithAUsefulAlternative` |
| K9 | The shopping list was one flat list | official run 08 | grouped by ingredient category | `OfficialKumaCasesTest.run08…` |
| K10 | Prose was remembered as foods to avoid or allergies ("avoid: diet", "allergy: stated", "avoid: plan exists yet") | our review of the official runs (the Judge did not report it) | words that describe the request end a food item | `RequestConstraintsTest.proseAroundARequestIsNotReadAsFoodsToAvoidOrAllergies` |
| K11 | "Swap Tuesday for something with spinach" returned a dish without spinach although a spinach recipe fitted | official run 10 (the Judge passed it; our review found it) | the requested food must be in the new dish: a pick without it is rejected and revised once, then a valid recipe with it is chosen; a day that already has it is kept; the reply says why | `MealPlanningAgentTest.anEditThatIgnoresTheRequestedIngredientIsRevisedAndThenFallsBack`, `…aDayThatAlreadyHasTheIngredientIsKeptWhenNoOtherRecipeHasIt`, `OfficialKumaCasesTest.run10…` |
| K12 | A plan listed in the message was ignored, and "apply the swap" made a second edit | official run 09 | a plan listed by recipe ids is adopted after the profile checks, differing names are pointed out, and "apply the swap" confirms the swap already made | `SmartRecipeFacadeTest.aPlanListedByRecipeIds…`, `OfficialKumaCasesTest.run09…` |
| K13 | gemma4 followed the Case's "Reply with a JSON object" and answered `{"reply": "Monday: r03\nTuesday: r04 …"}`; only Monday was read, the plan failed, and the plan made for the next swap had 7 dinners instead of 5 | gemma4 replay of official run 10 | answers in JSON, code blocks or with escaped line breaks are turned into plain lines before parsing; the system prompt asks for plain lines; the dinner count of a plan request is remembered | `OfficialKumaCasesTest.run10APlanAnsweredInJsonByTheModelIsRead`, `…run10APlanMadeForALaterSwapKeepsTheFiveDinnersAskedForEarlier`, `MealPlanningAgentTest.answersWrappedInJsonAreReadWithoutARevision`, `AIModelTest.aPlainAnswerIsLeftAsItIsAndAJsonAnswerBecomesPlainLines` |

The analysis of S1–S6 and K1–K13 (input, expected and observed behaviour, failure category, likely
cause) and the before/after results are in the Stage 3 report ([STAGE3_REPORT.md](STAGE3_REPORT.md), §5).
