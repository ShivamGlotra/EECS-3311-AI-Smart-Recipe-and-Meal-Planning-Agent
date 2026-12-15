"""The course's official KUMA evaluation (course-demo/evaluate.py) without Docker.

The course image only packages Python, Java 17 and evaluate.py; Case generation and judging happen
in KUMA's service either way. This script runs the same steps as evaluate.py with the same SDK
(kuma-defuzex[otlp]==0.3.10) and the same session protocol as java_session.py, but with folders of
this project instead of /workspace and /results (which macOS does not allow):

  workspace  kuma-eval/workspace/  my-agent.jar + requirement.md (what the image copies to /workspace)
  results    kuma-eval/results/    run_<id>-case.json, run_<id>.json, .kuma/ (what /results holds)

The Java agent runs from the project folder, so it reads the model settings in .env as usual.

    pip install "kuma-defuzex[otlp]==0.3.10"
    python kuma-eval/run_evaluation.py --local-check        # free: our own 2-turn Case, no key, no credits
    export KUMA_API_KEY=...                                 # then the official runs (uses credits)
    python kuma-eval/run_evaluation.py --runs 1
"""
from __future__ import annotations

import argparse
import json
import os
import queue
import shutil
import subprocess
import sys
import threading
from pathlib import Path

from kuma import create_run, to_json
from kuma.otlp import OtlpTraceReceiver

HERE = Path(__file__).resolve().parent
REPO = HERE.parent
LOCAL_CASE = {"case_id": "local_preflight", "input_type": "text", "inputs": [
    {"input_id": "in1", "payload_type": "text",
     "payload": "I'm vegetarian and allergic to peanuts. Plan 5 dinners under 30 minutes."},
    {"input_id": "in2", "payload_type": "text", "payload": "Swap Tuesday for something with spinach"}]}


class JavaSession:
    """java_session.py from course-demo, with the jar and working folder as parameters."""

    def __init__(self, jar: Path, cwd: Path):
        self.jar, self.cwd = jar, cwd

    def __enter__(self):
        env = {k: v for k, v in os.environ.items() if not k.startswith(("KUMA_", "DEFUZEX_", "OTEL_"))}
        self.process = subprocess.Popen(
            ["java", "-jar", str(self.jar), "--eval-session"], cwd=self.cwd, env=env,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            encoding="utf-8", errors="strict", text=True, bufsize=1)
        self.lines = queue.Queue(maxsize=2)
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.reader.start()
        self.sequence = 0
        return self

    def _read(self):
        try:
            while True:
                line = self.process.stdout.readline(1_048_577)
                if not line or len(line) > 1_048_576 or not line.endswith("\n"):
                    self.lines.put(None, timeout=1)
                    return
                self.lines.put(line, timeout=1)
        except (OSError, UnicodeError, queue.Full):
            return

    def ask(self, question, settings):
        if not isinstance(question, str):
            raise RuntimeError("Java session requires a text Input")
        self.sequence += 1
        request = {"id": str(self.sequence), "input": question, "otlp": dict(settings)}
        try:
            self.process.stdin.write(json.dumps(request) + "\n")
            self.process.stdin.flush()
            line = self.lines.get(timeout=120)
        except (BrokenPipeError, OSError, queue.Empty):
            raise RuntimeError("Java session stopped or exceeded 120 seconds") from None
        try:
            message = json.loads(line) if line else None
        except ValueError:
            raise RuntimeError("Java must return one JSON object per line") from None
        if not isinstance(message, dict) or message.get("id") != request["id"]:
            raise RuntimeError("Java response does not match the current Input")
        if "output" not in message or message["output"] is None:
            raise RuntimeError("Java response must include output")
        if message.get("telemetry_export_ok") is not True:
            print("Capture note: Java did not confirm Trace export; submitting the actual output.")
        return message["output"]

    def __exit__(self, exc_type, exc, traceback):
        try:
            self.process.stdin.close()
        except OSError:
            pass
        try:
            self.process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait()
        self.reader.join(timeout=2)
        self.process.stdout.close()
        if exc_type is None and self.process.returncode != 0:
            raise RuntimeError(f"Java session exited with code {self.process.returncode}")


def check_trace(item):
    """evaluate.py's check: retained Evidence, without printing bodies."""
    trace = to_json(item.submission)["extensions"].get("trace_evidence", {})
    spans = trace.get("spans", [])
    models = [span for span in spans if "model_content" in span]
    tools = [span for span in spans if "tool_content_status" in span]
    accepted = {"present", "redacted"}
    model_ok = any(all(span["model_content"].get(field, {}).get("status") in accepted
                       for field in ("input", "output")) for span in models)
    tool_ok = any(all(span["tool_content_status"].get(field) in accepted
                      for field in ("arguments", "result")) for span in tools)
    print("Trace spans/models/tools:", len(spans), len(models), len(tools))
    print("Trace reasons:", trace.get("reasons", []))
    if not spans:
        print("Capture note: no Trace spans were retained; evaluation can continue.")
    if not model_ok:
        print("Capture note: model request/response observations are missing.")
    if not tool_ok:
        print("Capture note: executed-tool arguments/result are missing.")


def prepare_workspace(workspace: Path, jar: Path) -> None:
    """What the Dockerfile does: my-agent.jar and requirement.md in the workspace."""
    if not jar.is_file():
        sys.exit(f"{jar} not found: run 'mvn package' first.")
    workspace.mkdir(parents=True, exist_ok=True)
    shutil.copy2(jar, workspace / "my-agent.jar")
    shutil.copy2(HERE / "requirement.md", workspace / "requirement.md")


def evaluate(workspace: Path, results: Path, max_steps: int, local: bool) -> str:
    """One Case, like evaluate.main(); returns the Judge status (or the Run state for --local-check)."""
    results.mkdir(parents=True, exist_ok=True)
    options = dict(repo_path=workspace, storage_path=results, agent_profile_path=workspace / "requirement.md",
                   max_steps=max_steps, track_files=True, upload_diff=False, save_local=True)
    if local:
        options.update(case_provider=lambda _ctx: LOCAL_CASE, judge=False, allow_local=True,
                       max_steps=len(LOCAL_CASE["inputs"]))
    with OtlpTraceReceiver() as receiver:
        run = create_run(trace_evidence=receiver.capture, **options)
        try:
            if not local:
                run.save_case(run.run_id + "-case.json")
            group = run.executed_strategy_group
            if group:
                print("Group:", group["strategy_group_id"], group["strategy_group_version"])
            with JavaSession(workspace / "my-agent.jar", REPO) as agent:
                while (case_input := run.get_input(full=True)) is not None:
                    print(f"> {case_input.payload}")
                    with receiver.step() as settings:
                        output = agent.ask(case_input.payload, settings)
                    print(f"  {output.get('intent')} ok={output.get('ok')}: {str(output.get('reply'))[:160]!r}")
                    run.submit(output)
            if run.report is not None:
                report = to_json(run.report)
                path = results / (report["run_id"] + ".json")
                path.write_text(json.dumps(report, indent=2), encoding="utf-8")
                print("Report:", path.name)
            for item in run.history:
                check_trace(item)
            print("Run state:", run.state)
            if run.report is not None:
                print("Status:", run.report.status)
                print("Issues:", len(run.report.issues))
                print("Evidence gaps:", len(run.report.evidence_gaps))
            print("Runtime warnings:", run.runtime_warnings)
            return run.report.status if run.report is not None else str(run.state)
        finally:
            if run.state in {"ready", "input_delivered"}:
                run.cancel()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--runs", type=int, default=1, help="official Cases to run one after another")
    parser.add_argument("--local-check", action="store_true",
                        help="our own 2-turn Case, no Judge: no key, no credits (like preflight)")
    parser.add_argument("--jar", type=Path, default=REPO / "target" / "smartplate-1.0.0.jar")
    parser.add_argument("--workspace", type=Path, default=HERE / "workspace")
    parser.add_argument("--results", type=Path, default=HERE / "results")
    args = parser.parse_args()

    max_steps = int(os.environ.get("KUMA_MAX_STEPS", "3"))
    if not 1 <= max_steps <= 10:
        raise ValueError("KUMA_MAX_STEPS must be between 1 and 10")
    if not args.local_check and not os.environ.get("KUMA_API_KEY"):
        sys.exit("Set KUMA_API_KEY in this terminal first (see kuma-eval/README.md).")
    prepare_workspace(args.workspace, args.jar)
    results = args.results / "local-check" if args.local_check else args.results
    statuses = []
    for n in range(1, (1 if args.local_check else args.runs) + 1):
        print(f"\n=== {'local check' if args.local_check else f'official run {n} of {args.runs}'} ===")
        try:
            statuses.append(evaluate(args.workspace, results, max_steps, args.local_check))
        except Exception as e:  # keep going with the next run; the message says what failed
            print(f"Run failed: {type(e).__name__}: {e}")
            statuses.append("failed")
    print("\nDone:", ", ".join(statuses))
    return 0


if __name__ == "__main__":
    sys.exit(main())
