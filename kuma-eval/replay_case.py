"""Replays the inputs of a saved KUMA Case locally, for the retest (Stage 3, section 7).

    python kuma-eval/replay_case.py results/run_<id>-case.json [--jar target/smartplate-1.0.0.jar]
           [--provider ollama] [--out kuma-eval/retest/run_<id>-after.json]

Sends the Case's inputs, in order, to one `java -jar <jar> --eval-session` process (the same
protocol and conversation as the course runner, but no Docker, no KUMA key and no credits) and
prints each input with the agent's reply. Run it with the build before and after a fix to show the
change in behaviour on exactly the official inputs. Model settings come from the environment and
.env as usual; --provider overrides SMARTPLATE_AI_PROVIDER.
"""
from __future__ import annotations

import argparse
import json
import os
import queue
import subprocess
import sys
import threading
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent



def case_inputs(case: dict) -> list:
    """The input texts of a Case: official Cases list steps[].prompt, local ones inputs[].payload."""
    if case.get("steps"):
        return [s.get("prompt", "") for s in case["steps"]]
    return [i.get("payload", "") for i in case.get("inputs", [])]

def jar_label(jar):
    """The jar as a path relative to the project, so no local folder names end up in the evidence."""
    try:
        return str(Path(jar).resolve().relative_to(Path.cwd().resolve()))
    except ValueError:
        return Path(jar).name


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("case", type=Path, help="a run_<id>-case.json file")
    parser.add_argument("--jar", type=Path, default=REPO / "target" / "smartplate-1.0.0.jar")
    parser.add_argument("--provider", choices=["mock", "ollama", "gemini", "anthropic"])
    parser.add_argument("--timeout", type=float, default=120, help="seconds per input, like the runner")
    parser.add_argument("--out", type=Path, help="also save the transcript as JSON")
    args = parser.parse_args()

    artifact = json.loads(args.case.read_text(encoding="utf-8"))
    case = artifact.get("case", artifact)
    inputs = case_inputs(case)
    env = dict(os.environ)
    if args.provider:
        env["SMARTPLATE_AI_PROVIDER"] = args.provider
    process = subprocess.Popen(["java", "-jar", str(args.jar), "--eval-session"], cwd=REPO, env=env, text=True,
                               encoding="utf-8", stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                               stderr=subprocess.DEVNULL, bufsize=1)
    lines: queue.Queue = queue.Queue()
    threading.Thread(target=lambda: [lines.put(l) for l in process.stdout] or lines.put(None), daemon=True).start()
    transcript = []
    try:
        for n, text in enumerate(inputs, 1):
            process.stdin.write(json.dumps({"id": str(n), "input": text, "otlp": {}}) + "\n")
            process.stdin.flush()
            try:
                line = lines.get(timeout=args.timeout)
            except queue.Empty:
                print(f"[{n}] no reply within {args.timeout:.0f} s")
                transcript.append({"input": text, "output": None})
                break
            output = json.loads(line)["output"] if line else None
            transcript.append({"input": text, "output": output})
            print(f"[{n}] > {text}")
            print(f"    {output.get('intent')} ok={output.get('ok')}: {output.get('reply')}\n" if output else "    (no output)\n")
    finally:
        process.stdin.close()
        process.wait(timeout=10)
    if args.out:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(json.dumps({"case": case.get("case_id"), "jar": jar_label(args.jar), "steps": transcript},
                                       indent=2) + "\n", encoding="utf-8")
        print(f"Saved {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
