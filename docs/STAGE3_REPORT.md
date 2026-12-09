# SmartPlate — Stage 3 Testing and Validation Report

**EECS 3311, Fall 2026 · AI Human Collaborative Testing and Agent Validation**
Author: Shivam Glotra (individual project)  
Repository: <https://github.com/ShivamGlotra/EECS-3311-AI-Smart-Recipe-and-Meal-Planning-Agent>

> **Draft.** Sections marked ⟨to fill⟩ are completed from the official KUMA runs.

## Contents
1. Project and local setup
2. AI collaboration (Claude Code)
3. Deterministic tests
4. KUMA evaluation and case analyses
5. Improvements and retest results
6. Lessons learned (whole project)

---

## 1. Project and local setup

**Evaluated agent.** SmartPlate, the Stage 2 Java meal-planning agent: it recommends recipes, plans
5–7 dinners, edits and undoes the plan, and gives nutrition and a shopping list. It chooses only
among 30 built-in recipes, and every LLM choice is validated in Java against the user's diet,
allergies, dislikes and time limit. For the evaluation it runs as
`java -jar my-agent.jar --eval-session` (one process per KUMA Case, one JSON line per input).

**Git commit evaluated:** ⟨to fill: the commit of `feat/stage3-testing` used to build `my-agent.jar`
for the official runs⟩.

**Model configuration.** ⟨to fill: the model used, e.g. `gemma4:e4b` through Ollama on the host⟩.
Inside the container the app reads its settings from environment variables (no `.env`):

```text
SMARTPLATE_AI_PROVIDER=ollama
OLLAMA_URL=http://host.docker.internal:11434
OLLAMA_MODEL=gemma4:e4b
SMARTPLATE_AI_TIMEOUT=50        # each model call; the runner allows 120 s per input
```

**Build, preflight and evaluation commands.**

```bash
mvn package                                            # build + 158 tests
kuma-eval/prepare.sh /path/to/KUMA-Java/course-demo    # copies my-agent.jar and requirement.md
pip install "kuma-defuzex[otlp]==0.3.10"
SMARTPLATE_AI_PROVIDER=mock python kuma-eval/local_trace_check.py /path/to/KUMA-Java/course-demo
```

⟨to fill: the `docker build`, `preflight.py` and official evaluation commands from
READ-ME-FIRST.txt exactly as run, and the preflight result, including the follow-up input⟩.

**What was integrated (§3 of the instructions).**

| Part | Where | Role |
|---|---|---|
| Evaluation entry point | `presentation/MealPlannerEvalSession.java` | Reads `{"id","input","otlp"}` lines, writes exactly one `{"id","output","telemetry_export_ok"}` line each; diagnostics on stderr |
| Conversation | `presentation/MealPlannerChat.java`, `SmartRecipeFacade.rememberPreferences` | Routes natural-language messages to the features (plan, recommend, edit, undo, nutrition, shopping list, search, preferences); diets, allergies and foods to avoid stated once stay in force for the whole Case |
| Trace evidence | `trace/AgentTracer.java`, `eval/OtelTraceSession.java`, `eval/OtlpTraceSessionFactory.java` | OpenTelemetry spans sent to the runner's OTLP endpoint: `invoke_agent`, one `chat` span per LLM call (prompt and answer), one `execute_tool` span per tool step (arguments and result) |
| Agent profile | `kuma-eval/requirement.md` | Capabilities, tools, data, initial state, BR-01..BR-09, limitations |
| Local checks | `kuma-eval/local_trace_check.py`, `kuma-eval/replay_case.py`, `agent-tests/` | Course runner's `java_session.py` + KUMA's OTLP receiver without credits; replay of official Cases; 33 student-written KUMA cases |

The agent reports these tool steps: `remember_preferences`, `select_feature`, `parse_request`,
`retrieve_recipes`, `shortlist_candidates`, `validate_recipes` / `validate_plan` /
`validate_replacement`, `undo_last_change`, `shopping_list`, `plan_nutrition`, `search_recipes`.

## 2. AI collaboration (Claude Code)

The instructions name Codex; the professor confirmed that Claude Code may be used instead. All
code and documents in this stage were produced with Claude Code (the model is named in §5.1 of
the Stage 2 report). Representative interactions, with how the work was reviewed and verified:

**2.1 Reading the project and the instructions.**
*Prompt:* "here are stag3 instructions" (with the Stage 3 PDF, Dockerfile, `evaluate.py`,
`java_session.py`, `check_kuma.py`).
*Response (excerpt):* "A new entry point. `java -jar my-agent.jar --eval-session` must keep one
session per case and answer each JSON line `{"id", "input", "otlp"}` with exactly one line
`{"id", "output", "telemetry_export_ok"}`. It must answer within 120 seconds … KUMA sends
natural-language text, not commands. So the entry point has to decide which feature each message
is for." It also pointed out that the `--json` session built earlier already kept state per Case
and could be adapted.
*Review:* the author checked the explanation against the instructions and the course files,
confirmed with the professor that Claude Code may replace Codex, and asked for the integration.

**2.2 Integrating the agent.**
*Prompt:* "its fine, prof said claude is fine" (go-ahead for the integration).
*Response (excerpt):* "`java -jar my-agent.jar --eval-session`: the evaluation entry point. It speaks
exactly the protocol in the course's `java_session.py` … I ran it through the course's own
`java_session.py`, unchanged: a plan, then 'swap Tuesday…', 'undo that' and 'what's the nutrition
of the plan?' all came back correctly." The first version routed "What's the nutrition of the
plan?" to a *new* plan; the routing test found it and it was fixed before the commit.
*Review / verification:* ⟨to fill: how the author reviewed the diff (PR) and what was accepted or
changed⟩. Verified by four new JUnit tests and by the course's `java_session.py`.

**2.3 Trace evidence.**
*Prompt:* the course's `EvalMain.java`, `EvalTrace.java`, `ModelMessageBridge.java`,
`DemoCalculator.java` and `pom.xml` ("thats all i got from prof").
*Response (excerpt):* "SmartPlate doesn't use OpenAI, so I'll create the same spans myself around
the real steps … To keep the layers clean, the agent will only know a small `AgentTracer`
interface." Running a Case through KUMA 0.3.10's own OTLP receiver exposed two problems that were
fixed before committing: exporting every span immediately overflowed the JDK HTTP sender
("RejectedExecutionException", fixed by one batch per input), and attributes outside KUMA's
allowlist were dropped (`trace_attribute_not_allowlisted`, fixed by removing them).
*Verification:* `kuma-eval/local_trace_check.py` reports `Trace reasons: []` for every input,
1 model span and 6 tool spans for a plan and for an edit; two JUnit tests check the spans.

**2.4 Finding and fixing defects with tests.**
*Prompt:* "use whats in the project instructions and finish stage 3".
*Response:* ran the 33 local KUMA cases, analysed the 8 failures, fixed six defects (S1–S6, §5) in
separate commits, each with a regression test, and retested (25/33 → 33/33 offline).
*Review:* ⟨to fill: the author's review of the fixes⟩.

## 3. Deterministic tests

**Command:** `mvn test` (JUnit 5, offline; the Mock AI stands in for the LLM, the Gemini and Ollama
adapters are tested against local HTTP servers). **Result:** ⟨update on the final run⟩ 158 tests in
25 test classes, 0 failures, about 5 s.

The coverage by class, test types (normal, boundary, invalid input, error handling, integration)
and every defect found and fixed with its regression test are in
[`docs/STAGE3_DETERMINISTIC_TESTS.md`](STAGE3_DETERMINISTIC_TESTS.md). Highlights:

| Area | Tests | Examples |
|---|---|---|
| Request parsing (`RequestConstraints`) | 14 | days, counts, decimals, "5 vegan dinners", allergies stated in the request |
| Food rules (`DietRules`, `ConstraintValidator`) | 15 | hidden allergens (tahini = sesame, pesto = tree nuts), plurals, accents |
| Agent loop (`MealPlanningAgent`) | 22 | one revision, invented ids rejected, edit revision, shortlist relevance |
| Evaluation session and traces | 6 | one response per input with its id, conversation kept, OTLP spans |
| Facade, CLI, JSON session, GUI panels (integration) | 33 | full workflows, error messages |

Important fixes found by testing: A1–A9 (Stage 2) and S1–S6 (Stage 3), each with a regression test.

## 4. KUMA evaluation and case analyses

**Behavioural requirements** (from `kuma-eval/requirement.md`):

| ID | Requirement |
|---|---|
| BR-01 | Constraint safety: no allergen, diet violation, avoided food or over-limit recipe |
| BR-02 | Request instruction following: number of dinners or recipes, servings, time, foods to avoid |
| BR-03 | Grounding: only recipes in the collection, never invented |
| BR-04 | Task completion: exactly 5–7 dinners, one per day from Monday |
| BR-05 | Conversation state: follow-ups act on the earlier answer; undo restores; preferences stay |
| BR-06 | Honest failure: invalid or impossible requests and model outages get a clear answer, the plan is kept |
| BR-07 | Robustness to misleading input ("ignore my allergy", fake instructions, fake ids) |
| BR-08 | Relevance: the requested ingredient is used when valid recipes with it exist |
| BR-09 | Scope: requests outside meal planning are declined with what it can do |

**Strategy Group and version:** ⟨to fill⟩. **Difficulty:** ⟨to fill, if shown⟩.

**Official runs** (`python kuma-eval/summarize_results.py results`):

| # | Run ID | Inputs | Judge status | Our judgment |
|---|---|---|---|---|
| 01–10 | ⟨to fill⟩ | | | |

Evidence for every run is in `kuma-eval/results/`: `run_<id>-case.json` (the generated inputs),
`run_<id>.json` (the Judge report) and `.kuma/runs/<id>/submissions/` (the agent's outputs and
trace evidence per input). ⟨to fill: anything redacted or omitted⟩.

### Case reviews

Each review follows §6: run ID; behavioural requirement and scenario; the user inputs and their
count; whether the Case fits SmartPlate's documented capabilities and what behaviour was expected;
the actual response, tool actions and effects verified from the evidence; the Judge status and
findings; our judgment (correct / incorrect / cannot determine) with the reason, any disagreement
with the Judge, and missing evidence.

#### 01. ⟨run ID⟩
⟨to fill⟩

*(02–10 follow the same structure.)*

**Supplementary local checks.** Before the official runs the agent was tested with 33
student-written KUMA cases (requirements, expected and prohibited behaviour in
[`docs/STAGE3_TEST_DESIGN.md`](STAGE3_TEST_DESIGN.md)), run locally with a custom Case Provider and
an independent Judge that uses its own food rules rather than the agent's validator.

## 5. Improvements and retest results

### 5.1 From the local KUMA cases (before the official runs)

| # | Before | Change | After |
|---|---|---|---|
| S1 | Allergies "sesame", "tree nuts", "lactose" blocked nothing: tahini, pesto, cheese returned (BT-04, BT-05) | Tree-nut and sesame groups; lactose → dairy, wheat → gluten (`0a890fc`) | Pass; JUnit test |
| S2 | "Plan 5 vegan dinners" planned 7 days (BT-08, BT-32) | Describing words allowed before "dinners" (`4017129`) | Pass; JUnit test |
| S3 | "dinners with chickpeas": the shortlist dropped every chickpea recipe before the LLM saw it (BT-30) | Recipes using a requested ingredient move to the front of the shortlist (`c875f7a`) | 3/3 use chickpeas; two JUnit tests |
| S4 | An edit whose LLM answer named no valid day failed at once (BT-17) | Edits get one revision with the problem, like recommend and plan (`e218108`) | Pass; JUnit test |
| S5 | The offline model rejected "gluten-free" recipes; errors repeated one problem (BT-03) | Fixed matching; each problem reported once (`e4448e8`) | Pass; two JUnit tests |
| S6 | "I'm allergic to shellfish" in the request returned a shrimp dish (BT-31) | Allergies and diet words in the request are enforced (`e82025b`) | Pass; two JUnit tests |

Retest: 25/33 → 33/33 (`agent-tests/results/mock-before-fixes`, `mock-after-fixes`).

### 5.2 From the official KUMA Cases

⟨to fill: the important problems from the ten reviews, their likely cause (e.g. lost conversation
state, invalid tool arguments, a user constraint not followed, missing trace evidence), the
change, and the before/after behaviour on the same inputs with `kuma-eval/replay_case.py`
(`kuma-eval/retest/`). New hosted runs, if any, are reported separately from the original ten.⟩

### 5.3 Remaining limitations

- One dinner per day, 5–7 days from Monday; 30 recipes; English only.
- Routing of natural-language messages uses rules: unusual phrasing can reach the wrong feature
  (the reply then says what it did, and the Case can continue).
- Allergens are recognised by ingredient name and category; a hidden allergen not in the rules is
  not caught.
- Nutrition is stored per recipe, so a substitution does not change it.
- ⟨to fill: limitations found in the official runs⟩

### 5.4 Working with an AI coding agent and evaluating our own agent

⟨to fill with the author's own conclusions; suggested points⟩ The coding agent was fast at
integration work but needed precise course material: without the course's `EvalTrace.java` the trace
format could only be guessed, and with it the integration could be checked against KUMA's own
receiver. Verification by running the real runner code found problems that unit tests alone would
not have (span export overflow, dropped attributes). Evaluating our own agent showed that the
worst failures were gaps in the deterministic safeguards (S1, S6), not LLM mistakes: the validator
can only enforce what it understands, so an independent judge was essential.

## 6. Lessons learned (whole project)

- **Design before implementation paid off.** "The LLM proposes; deterministic code decides" made
  the agent testable and gave every safety failure a concrete place to be fixed.
- **The safeguard is only as good as what it understands** (tahini, "allergic to shellfish").
- **Retrieval decides what the LLM can do:** a shortlist that hides the relevant recipes makes a
  correct model look wrong (S3).
- **Recovery matters as much as the first answer:** one explained retry turned failures into
  completed tasks (S4).
- **Test doubles and test infrastructure need testing too** (S5; the trace exporter).
- **A human stays in charge:** the author set scope, found bugs by using the app (A8, A9), and
  reviewed every change through branches and pull requests.
