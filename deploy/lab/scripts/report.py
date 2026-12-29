"""Pool completed stress JSON reports for one workload without starting any services."""

import argparse
import json
import sys
from pathlib import Path

from stress import print_summary, save_report, summarize


def combine(paths):
    sources = {}
    for path in paths:
        report = json.loads(path.read_text(encoding="utf-8"))
        if (
            not isinstance(report, dict)
            or report.get("percentile_method") != "nearest_rank"
            or "trials_file" not in report
            or report["options"]["repeat"] < 2
            or report["warmup"] != 1
        ):
            raise ValueError(f"Expected a completed stress --repeat report: {path.name}")
        name = report["trials_file"]
        if Path(name).name != name or not name.endswith(".jsonl") or name in sources:
            raise ValueError(f"Invalid or repeated trial log: {name}")
        sources[name] = (path.with_name(name), report)

    keys = ("shape", "count", "workers", "users", "fault")

    def trials():
        for path, report in sources.values():
            with path.open(encoding="utf-8") as stream:
                rows = [json.loads(line) for line in stream]
            if len(rows) != report["options"]["repeat"] or summarize(rows) != report["summary"]:
                raise ValueError(f"Trial log does not match its report: {path.name}")
            for key in keys:
                if rows[0][key] != report["options"][key]:
                    raise ValueError(f"Mismatched {key} in {path.name}")
            yield from rows

    # Verify each source separately, then pool requests and lag readings across every source.
    summary = summarize(trials())
    _, first = next(iter(sources.values()))
    options = {key: first["options"][key] for key in keys}
    options["repeat"] = summary["create"]["visible_ms"]["n"]
    return {
        "options": options,
        "warmup": len(sources),
        "trials_files": list(sources),
        "percentile_method": "nearest_rank",
        "summary": summary,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "files", type=Path, nargs="+", help="stress summary JSON next to its original JSONL"
    )
    result = combine(parser.parse_args().files)
    print(f"완료한 실험 {len(result['trials_files'])}개 · 측정 {result['options']['repeat']}회")
    print_summary(result["summary"])
    print("통합 기록", save_report("combined", result))


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, TypeError) as error:
        sys.exit(f"FAILED  {error}")
