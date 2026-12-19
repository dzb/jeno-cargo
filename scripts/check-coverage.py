#!/usr/bin/env python3
"""Check Jeno's JaCoCo XML report against line/branch coverage thresholds.

Reads the report-level counters produced by `jacococli report --xml` and
fails with exit 1 when line or branch coverage falls below the gate.
"""
import argparse
import sys
import xml.etree.ElementTree as ET

DEFAULT_LINE_MIN = 80.0
DEFAULT_BRANCH_MIN = 72.0


def counters(report):
    result = {}
    for counter in report.findall("counter"):
        kind = counter.get("type")
        missed = int(counter.get("missed", "0"))
        covered = int(counter.get("covered", "0"))
        result[kind] = (missed, covered)
    return result


def percent(missed, covered):
    total = missed + covered
    return 100.0 if total == 0 else (covered * 100.0 / total)


def main():
    parser = argparse.ArgumentParser(description="Enforce Jeno JaCoCo coverage thresholds")
    parser.add_argument("xml", help="path to target/coverage/jacoco.xml")
    parser.add_argument("--line-min", type=float, default=DEFAULT_LINE_MIN,
                        help="minimum LINE coverage percentage")
    parser.add_argument("--branch-min", type=float, default=DEFAULT_BRANCH_MIN,
                        help="minimum BRANCH coverage percentage")
    args = parser.parse_args()

    try:
        report = ET.parse(args.xml).getroot()
    except (OSError, ET.ParseError) as error:
        print(f"coverage: cannot read {args.xml}: {error}", file=sys.stderr)
        return 1

    values = counters(report)
    missing = [kind for kind in ("LINE", "BRANCH") if kind not in values]
    if missing:
        print(f"coverage: {args.xml} has no report-level counter for {', '.join(missing)}",
              file=sys.stderr)
        return 1

    line_missed, line_covered = values["LINE"]
    branch_missed, branch_covered = values["BRANCH"]
    line_pct = percent(line_missed, line_covered)
    branch_pct = percent(branch_missed, branch_covered)

    print(f"coverage: lines {line_pct:.2f}% ({line_covered}/{line_covered + line_missed}), "
          f"branches {branch_pct:.2f}% ({branch_covered}/{branch_covered + branch_missed})")

    failures = []
    if line_pct + 1e-9 < args.line_min:
        failures.append(f"line coverage {line_pct:.2f}% < {args.line_min:.2f}%")
    if branch_pct + 1e-9 < args.branch_min:
        failures.append(f"branch coverage {branch_pct:.2f}% < {args.branch_min:.2f}%")
    if failures:
        for failure in failures:
            print(f"coverage gate failed: {failure}", file=sys.stderr)
        return 1

    print(f"coverage gate passed (line >= {args.line_min:.2f}%, "
          f"branch >= {args.branch_min:.2f}%)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
