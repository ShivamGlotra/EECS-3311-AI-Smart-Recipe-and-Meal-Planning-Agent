# Official KUMA evaluation (Stage 3)

The course runner (`KUMA-Java/course-demo`: Dockerfile, `evaluate.py`, `java_session.py`,
`preflight.py`, `local_model.py`) starts `java -jar my-agent.jar --eval-session` once per KUMA Case
and sends one JSON line per input. SmartPlate's side of that protocol:

| Item | Where |
|---|---|
| Entry point `--eval-session` | `src/main/java/com/smartplate/presentation/MealPlannerEvalSession.java` |
| Natural-language routing and conversation memory | `MealPlannerChat.java`, `SmartRecipeFacade.rememberPreferences` |
| Agent profile for case generation | [`requirement.md`](requirement.md) |
| Protocol tests | `src/test/java/com/smartplate/presentation/MealPlannerEvalSessionTest.java` |

Protocol: input `{"id": "1", "input": "<message>", "otlp": {...}}`, output exactly one line
`{"id": "1", "output": {"reply": "...", "ok": true, "intent": "plan", "plan": [...], "profile": {...},
"agent_trace": [...]}, "telemetry_export_ok": false}`. Diagnostics go to stderr. One process keeps
the whole conversation of a Case (profile, plan, undo history, stated preferences).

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
3. **Build the image, run `preflight.py`, then the official evaluation**, exactly as in
   `READ-ME-FIRST.txt` (PowerShell or Bash), with `KUMA_API_KEY` set in the terminal and the
   results directory mounted at `/results`. Repeat until there are 10 completed Cases with distinct
   run IDs; check `Run state: report_ready` for each.
4. **Keep the evidence:** `results/run_<id>-case.json`, `results/run_<id>.json` and the hidden
   `results/.kuma/` folder for each run. Redact anything sensitive before committing.
