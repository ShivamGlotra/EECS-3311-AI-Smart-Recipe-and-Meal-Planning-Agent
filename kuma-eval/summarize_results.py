"""Summarises the official KUMA results folder for the ten Case reviews (Stage 3, section 6).

    python kuma-eval/summarize_results.py path/to/results [--out kuma-eval/results-summary.md]

For every run_<id>.json report it pairs run_<id>-case.json (the generated inputs) and the hidden
.kuma/runs/<id>/submissions/step-*.json files (SmartPlate's actual output and the trace evidence of
each input), and prints: run ID, number of inputs, Judge status, confidence, issues, evidence gaps,
and per input the message, the agent's reply, the feature it chose and the trace span counts.
Nothing is sent anywhere; the original files are not changed.
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path


def load(path: Path):
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as e:
        return {"_error": f"{path.name}: {e}"}


def trace_counts(step: dict) -> str:
    trace = (step.get("extensions") or {}).get("trace_evidence") or {}
    spans = trace.get("spans", [])
    models = sum(1 for s in spans if "model_content" in s)
    tools = sum(1 for s in spans if "tool_content_status" in s)
    reasons = trace.get("reasons", [])
    return f"{len(spans)} spans, {models} model, {tools} tool" + (f"; reasons {reasons}" if reasons else "")


def short(text, limit=400) -> str:
    text = " ".join(str(text).split())
    return text if len(text) <= limit else text[:limit - 3] + "..."



def case_inputs(case: dict) -> list:
    """The input texts of a Case: official Cases list steps[].prompt, local ones inputs[].payload."""
    if case.get("steps"):
        return [s.get("prompt", "") for s in case["steps"]]
    return [i.get("payload", "") for i in case.get("inputs", [])]

def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("results", type=Path)
    parser.add_argument("--out", type=Path, help="write the Markdown here instead of printing it")
    args = parser.parse_args()

    reports = sorted(p for p in args.results.glob("run_*.json") if not p.name.endswith("-case.json"))
    log = args.results.parent / "eval-log.txt"
    if log.exists():
        order = [l.split("Report: ", 1)[1].strip() for l in log.read_text(encoding="utf-8").splitlines()
                 if l.startswith("Report: ")]
        reports.sort(key=lambda p: order.index(p.name) if p.name in order else len(order))
    if not reports:
        print(f"No run_<id>.json reports in {args.results}", file=sys.stderr)
        return 1
    rows, details = [], []
    for n, report_path in enumerate(reports, 1):
        report = load(report_path)
        run_id = report.get("run_id", report_path.stem)
        case = load(args.results / f"{run_id}-case.json").get("case", {})
        title = case.get("title", "")
        inputs = case_inputs(case)
        steps = [load(p) for p in sorted((args.results / ".kuma" / "runs" / run_id / "submissions").glob("step-*.json"))]
        issues = report.get("issues", [])
        gaps = report.get("evidence_gaps", [])
        rows.append(f"| {n:02d} | `{run_id}` | {len(inputs)} | **{report.get('status')}** | "
                    f"{report.get('confidence')} | {len(issues)} | {len(gaps)} |")
        lines = [f"## {n:02d}. `{run_id}`", "",
                 f"- Case: `{case.get('case_id')}` {title}; inputs: {len(inputs)}; steps saved: {len(steps)}",
                 f"- Judge: **{report.get('status')}** (confidence {report.get('confidence')}, "
                 f"stop reason {report.get('stop_reason')})",
                 f"- Evidence: `{run_id}-case.json`, `{report_path.name}`, `.kuma/runs/{run_id}/submissions/`", ""]
        ext = report.get("extensions") or {}
        if ext:
            lines.append("- Report extensions: " + short(json.dumps(ext), 600))
        for i, item in enumerate(inputs):
            step = steps[i] if i < len(steps) else {}
            output = step.get("output") if isinstance(step.get("output"), dict) else {}
            lines += [f"### Input {i + 1}", "", f"> {short(item, 800)}", "",
                      f"- Submission status: {step.get('status', 'missing')}; feature: `{output.get('intent')}`; "
                      f"ok: {output.get('ok')}; trace: {trace_counts(step) if step else 'missing'}",
                      f"- Reply: {short(output.get('reply', step.get('output', '')), 900)}", ""]
            if output.get("plan"):
                lines.append("- Plan: " + ", ".join(f"{m.get('day')}={m.get('id')} {m.get('name')}"
                                                    for m in output["plan"]))
            if output.get("recipes"):
                lines.append("- Recipes: " + ", ".join(f"{r.get('id')} {r.get('name')}" for r in output["recipes"]))
            lines.append("")
        lines.append("### Judge issues")
        lines += [f"- {short(json.dumps(i), 700)}" for i in issues] or ["- none"]
        lines.append("")
        lines.append("### Evidence gaps")
        lines += [f"- {short(json.dumps(g), 500)}" for g in gaps] or ["- none"]
        details += lines + [""]
    text = "\n".join(["# Official KUMA runs: summary", "",
                      "| # | Run ID | Inputs | Judge status | Confidence | Issues | Evidence gaps |",
                      "|---|---|---|---|---|---|---|", *rows, "", *details])
    if args.out:
        args.out.write_text(text + "\n", encoding="utf-8")
        print(f"Wrote {args.out} ({len(reports)} runs)")
    else:
        print(text)
    return 0


if __name__ == "__main__":
    sys.exit(main())
