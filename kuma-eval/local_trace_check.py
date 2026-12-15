"""Local check before the official evaluation: no KUMA key, no credits.

Runs one three-turn Case through the course runner's own java_session.py, with KUMA's OTLP trace
receiver, exactly as evaluate.py does, but with a student-written Case and no Judge. It prints the
course's check_trace() result for every input. Needs `pip install "kuma-defuzex[otlp]==0.3.10"`,
the course-demo folder, and my-agent.jar + requirement.md copied into /workspace (or edit WORKSPACE).

    python kuma-eval/local_trace_check.py /path/to/KUMA-Java/course-demo
"""
import sys

WORKSPACE = "/workspace"
sys.path.insert(0, sys.argv[1])  # course-demo: java_session.py, evaluate.py

from kuma import create_run, to_json  # noqa: E402
from kuma.otlp import OtlpTraceReceiver  # noqa: E402
from java_session import JavaSession  # noqa: E402
from evaluate import check_trace  # noqa: E402

STEPS = ["I'm vegetarian and allergic to peanuts. Plan 5 dinners under 30 minutes.",
         "Swap Tuesday for something with spinach",
         "undo that"]
CASE = {"case_id": "local_trace_check", "input_type": "text",
        "inputs": [{"input_id": f"in{i}", "payload_type": "text", "payload": text}
                   for i, text in enumerate(STEPS, 1)]}

with OtlpTraceReceiver() as receiver:
    run = create_run(repo_path=WORKSPACE, agent_profile_path=f"{WORKSPACE}/requirement.md",
                     case_provider=lambda _ctx: CASE, max_steps=len(STEPS), judge=False, allow_local=True,
                     track_files=False, save_local=False, trace_evidence=receiver.capture)
    with JavaSession() as agent:
        while (case_input := run.get_input(full=True)) is not None:
            with receiver.step() as settings:
                output = agent.ask(case_input.payload, settings)
            print(f"> {case_input.payload}\n  {output['intent']} ok={output['ok']}: {output['reply'][:100]!r}")
            run.submit(output)
    for item in run.history:
        check_trace(item)
        spans = to_json(item.submission)["extensions"].get("trace_evidence", {}).get("spans", [])
        print("  spans:", ", ".join(s["name"] for s in spans))
    print("Run state:", run.state)
