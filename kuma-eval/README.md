# Official KUMA evaluation (Stage 3)

The course runner (`KUMA-Java/course-demo`: Dockerfile, `evaluate.py`, `java_session.py`,
`preflight.py`, `local_model.py`) starts `java -jar my-agent.jar --eval-session` once per KUMA Case
and sends one JSON line per input. SmartPlate's side of that protocol:

| Item | Where |
|---|---|
| Entry point `--eval-session` | `src/main/java/com/smartplate/presentation/MealPlannerEvalSession.java` |
| Natural-language routing and conversation memory | `MealPlannerChat.java`, `SmartRecipeFacade.rememberPreferences` |
| Agent profile for case generation | [`requirement.md`](requirement.md) |
| Trace evidence (OTLP) | `src/main/java/com/smartplate/eval/` (OpenTelemetry), `trace/AgentTracer.java` (what the agent reports) |
| Protocol and trace tests | `MealPlannerEvalSessionTest.java`, `eval/OtelTraceSessionTest.java` |
| Local check with KUMA's trace receiver | [`local_trace_check.py`](local_trace_check.py) |

Protocol: input `{"id": "1", "input": "<message>", "otlp": {...}}`, output exactly one line
`{"id": "1", "output": {"reply": "...", "ok": true, "intent": "plan", "plan": [...], "profile": {...},
"agent_trace": [...]}, "telemetry_export_ok": true}`. Diagnostics go to stderr. One process keeps
the whole conversation of a Case (profile, plan, undo history, stated preferences).

**Trace evidence.** For every input the session exports OpenTelemetry spans to the OTLP endpoint in
the input's `otlp` settings (as the course's `EvalTrace.java` does) and sets `telemetry_export_ok`
only after delivery is confirmed: one `invoke_agent SmartPlate` span; a `chat <model>` span per LLM
call with `gen_ai.input.messages` (the prompt) and `gen_ai.output.messages` (the answer); and an
`execute_tool <name>` span with `gen_ai.tool.call.arguments` and `gen_ai.tool.call.result` for each
tool step: `separate_quoted_material`, `remember_preferences`, `select_feature`, `parse_request`,
`retrieve_recipes`, `shortlist_candidates`, `validate_recipes` / `validate_plan` /
`validate_replacement`, `check_relevance`, `choose_relevant_recipe`, `adopt_listed_plan`,
`undo_last_change`, `shopping_list`, `plan_nutrition`, `search_recipes`, `show_recipe`. Only attributes on KUMA's
allowlist are used, so nothing is dropped. Steps without an LLM call (undo, shopping list,
nutrition) correctly have no model span.

## Without Docker

The Stage 3 instructions run `evaluate.py` inside the course's Docker image. If Docker is not
available, [`run_evaluation.py`](run_evaluation.py) runs the same steps on the machine itself: the
same SDK (`kuma-defuzex[otlp]==0.3.10`), the same session protocol (`java_session.py` with the jar
and folder as parameters), the same Case, report and `.kuma/` files. Only the paths differ:
`kuma-eval/workspace/` instead of `/workspace` and `kuma-eval/results/` instead of `/results`. The
agent runs from the project folder, so it uses the model in `.env`.

```bash
pip install "kuma-defuzex[otlp]==0.3.10"
mvn package
python kuma-eval/run_evaluation.py --local-check          # no key, no credits: a 2-turn Case
export KUMA_API_KEY="$(grep '^KUMA_API_KEY=' .env | cut -d= -f2- | tr -d '"')"
python kuma-eval/run_evaluation.py --runs 1               # one official Case first
python kuma-eval/run_evaluation.py --runs 9               # then the rest
```

## Steps

1. **Build and copy** into the course folder:
   ```bash
   kuma-eval/prepare.sh /path/to/KUMA-Java/course-demo
   ```
2. **Model configuration.** Inside Docker the app reads its settings from environment variables
   (there is no `.env` in the container). For the local gemma4 model through Ollama on the host:
   ```text
   SMARTPLATE_AI_PROVIDER=ollama
   OLLAMA_URL=http://host.docker.internal:11434
   OLLAMA_MODEL=gemma4:e4b
   SMARTPLATE_AI_TIMEOUT=50        # the runner waits at most 120 s per input
   ```
   or for Gemini: `SMARTPLATE_AI_PROVIDER=gemini`, `GEMINI_API_KEY`, `GEMINI_MODEL`. Pass them with
   `-e NAME` on `docker run`. Never put a key in a file that is committed.
3. **The course's bundled calculator example** (§3 of the instructions), in the same image:
   ```bash
   kuma-eval/build_bundled_example.sh "$DEMO/java-example" "$DEMO"
   (cd "$DEMO" && docker build -t kuma-bundled . && mkdir -p bundled-results && \
    docker run --rm -e PREFLIGHT_MOCK_MODEL=1 -v "$PWD/bundled-results:/results" kuma-bundled python preflight.py)
   kuma-eval/prepare.sh "$DEMO"      # put SmartPlate back as my-agent.jar
   ```
   Result: `bundled-example-output.txt` (execution PASS; the example leaves its tool step untraced
   unless `EVAL_CAPTURE_TOOL_GAPS=1`).

   **Optional local check (no key, no credits)** with KUMA's own trace receiver:
   ```bash
   pip install "kuma-defuzex[otlp]==0.3.10"
   SMARTPLATE_AI_PROVIDER=mock python kuma-eval/local_trace_check.py /path/to/KUMA-Java/course-demo
   ```
   Expected: three answers (plan, edit, undo), `Trace reasons: []` for every input, 1 model span and
   6 tool spans for the plan and the edit.
4. **Build the image, run `preflight.py`, then the official evaluation.** These are the commands
   used for the submitted runs (zsh on macOS; in bash leave out `setopt`). The key comes from the
   git-ignored `.env` and is never printed:
   ```bash
   setopt interactivecomments
   export KUMA_API_KEY="$(grep '^KUMA_API_KEY=' .env | cut -d= -f2- | tr -d '"')"
   DEMO="/path/to/KUMA-Java/course-demo"
   kuma-eval/prepare.sh "$DEMO" && cd "$DEMO"
   docker build -t smartplate-kuma .
   MODEL=(-e SMARTPLATE_AI_PROVIDER=ollama -e OLLAMA_URL=http://host.docker.internal:11434 \
          -e OLLAMA_MODEL=gemma4:e4b -e SMARTPLATE_AI_TIMEOUT=50)
   INPUTS='["I am vegetarian and allergic to peanuts. Plan 5 dinners under 30 minutes.",
            "Swap Tuesday for something with spinach", "Undo that"]'
   mkdir -p preflight-results results
   docker run --rm "${MODEL[@]}" -e PREFLIGHT_INPUTS="$INPUTS" \
     -v "$PWD/preflight-results:/results" smartplate-kuma python preflight.py 2>&1 | tee preflight-output.txt
   for i in $(seq 1 10); do
     docker run --rm -e KUMA_API_KEY -e KUMA_MAX_STEPS=3 "${MODEL[@]}" \
       -v "$PWD/results:/results" smartplate-kuma 2>&1 | tee -a eval-log.txt
   done
   grep -c "Run state: report_ready" eval-log.txt      # must be 10
   ```
   `preflight.py` needs a mounted `/results` folder, and the model settings must be an array so
   that each `-e` reaches Docker separately (zsh does not split a plain string).
5. **Summarise the ten runs** for the Case reviews (run ID, inputs, Judge status, issues, the agent's
   replies and trace counts per input):
   ```bash
   python kuma-eval/summarize_results.py /path/to/course-demo/results --out kuma-eval/results-summary.md
   ```
6. **Retest without credits:** replay an official Case's exact inputs against a build, before and
   after a fix (same protocol and conversation as the runner):
   ```bash
   python kuma-eval/replay_case.py results/run_<id>-case.json --provider ollama \
          --jar path/to/before.jar --out kuma-eval/retest/run_<id>-before.json
   python kuma-eval/replay_case.py results/run_<id>-case.json --provider ollama \
          --out kuma-eval/retest/run_<id>-after.json
   ```
   The replays kept as evidence are in `kuma-eval/retest/`: `before-mock/` and `after-mock/` (the code
   of the official runs and the fixed code, Mock AI), `gemma4-before-k13/` and `after-gemma4/`
   (gemma4, before and after K13). On macOS, use `python3`.
7. **Keep the evidence:** `results/run_<id>-case.json`, `results/run_<id>.json` and the hidden
   `results/.kuma/` folder for each run (KUMA's own `.gitignore` there hides it, so add it with
   `git add -f`). Check for the key before committing:
   `grep -rl "$KUMA_API_KEY" kuma-eval/ && echo "STOP: key found" || echo "clean"`.
