"""Compare paired durations in milliseconds. Python 3.9+, standard library."""
import argparse
import csv
import math
import statistics

FAILURES = {"crash", "timeout", "error", "blocked", "skipped"}


def value(raw):
    item = raw.strip().lower()
    if item in FAILURES:
        return item
    number = float(item)
    if not math.isfinite(number) or number < 0:
        raise ValueError("expected nonnegative finite milliseconds or a status")
    return number


def summary(values, medians):
    if medians and isinstance(values[0], str):
        return values[0]
    numbers = [v for v in values if isinstance(v, float)]
    flags = sorted(set(v for v in values if isinstance(v, str)))
    label = ""
    if numbers:
        label = f"{statistics.median(numbers):.6g}"
        if len(numbers) > 1:
            label += f" [{min(numbers):.6g}–{max(numbers):.6g}]"
    for flag in flags:
        label += f" {values.count(flag)} {flag}"
    return label.strip()


def render(stream, medians=False):
    reader = csv.reader(stream, strict=True)
    if next(reader, []) != ["case", "context", "before_ms", "after_ms"]:
        raise ValueError("expected header case,context,before_ms,after_ms")
    groups = {}
    for row in reader:
        if len(row) != 4 or not all(x.strip() for x in row):
            raise ValueError(f"line {reader.line_num} needs four nonempty fields")
        key = tuple(x.strip() for x in row[:2])
        if medians and key in groups:
            raise ValueError("one summary row per case and context required")
        try:
            groups.setdefault(key, []).append(tuple(map(value, row[2:])))
        except ValueError as exc:
            raise ValueError(f"line {reader.line_num}: {exc}") from exc
    if not groups:
        raise ValueError("no comparisons supplied")

    def clean(s):
        if not all(c.isprintable() for c in s):
            raise ValueError("control characters in label")
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("|", "&#124;")

    rows = ["| Case | Context | Pairs | Before ms | After ms | Observation |",
            "|---|---|---:|---:|---:|---|"]
    for (case, context), pairs in groups.items():
        a, b = zip(*pairs)
        statuses = [x for x in a + b if isinstance(x, str)]
        if statuses:
            if any(x in ("blocked", "skipped") for x in statuses):
                note = "Incomplete"
            elif all(isinstance(x, float) for x in b):
                note = "Baseline failure → completed"
            elif all(isinstance(x, float) for x in a):
                note = "Candidate failure"
            else:
                note = "Failures on both sides"
        elif 0 in a + b:
            note = "Zero recorded, check timer resolution"
        else:
            old, new = statistics.median(a), statistics.median(b)
            if not all(math.isfinite(t) for t in (old, new, old/new, new/old*100)):
                raise ValueError("timing outside numeric range")
            if old == new:
                note = "Same median"
            elif abs(new/old-1) < 0.0001:
                note = "Under 0.01% slower" if new > old else "Under 0.01% faster"
            elif new > old:
                note = f"Slower by {(new/old-1)*100:.3g}%"
            else:
                ratio = old/new
                label = f"{ratio:.5g}"
                if ratio < 10 <= float(label):
                    label = "under 10"
                note = f"{label}× faster"
            if not medians and len(pairs) < 3:
                note += " (few trials)"
            if len(pairs) > 1 and max(min(a), min(b)) <= min(max(a), max(b)):
                note += " (ranges overlap)"
        n = "—" if medians else len(pairs)
        rows.append(f"| {clean(case)} | {clean(context)} | {n} | {summary(a, medians)} | {summary(b, medians)} | {note} |")
    caption = ("Supplied medians. Trial counts and variation unknown to this tool." if medians
               else "Median [min–max] of completed timings. Statuses include all failed or missing runs.")
    return "\n".join(rows + ["", caption + " Descriptive only. Verify matching workloads and outputs separately."])


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("csv_file")
    cli.add_argument("--medians", action="store_true", help="each row already contains medians")
    args = cli.parse_args()
    try:
        with open(args.csv_file, encoding="utf-8-sig", newline="") as src:
            print(render(src, args.medians))
    except (OSError, ValueError, csv.Error) as exc:
        cli.error(str(exc))
