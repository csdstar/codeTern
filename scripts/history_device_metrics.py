#!/usr/bin/env python3
"""Check complete Android history benchmark runs from System.out, with no device access.

Pass one log per instrumentation run. Only the fixed numeric benchmark schema can
reach stdout. A decreasing ART counter invalidates allocation estimates for that
process, without discarding valid timing, byte and cache measurements.
"""
import csv
from math import isfinite
from pathlib import Path
import re
from statistics import median
import sys

from history_benchmark import SafeParser, encoded


KINDS = ("wire", "offline", "cache")
CACHE = ("save", "reopen", "warm_read", "unchanged", "patch")
OFFLINE = ("initial", "reentry", "recreated", "short")
VIEWS = ("full", "summary")
BASE = "heap_before heap_after"
FIELDS = {
    "wire": BASE + " allocated_bytes total view turns items tx_bytes rx_bytes output_bytes simulated_kib_s "
                   "rtt_ms delay_ms wait_ms decode_merge_ms markdown_rows_ms compose_ms visible_ms",
    "offline": BASE + " stage elapsed_ms turns items truncated rpc_messages",
    "cache": BASE + " allocated_bytes input_mib stage elapsed_us process_cpu_ms",
}
CACHE_FIELDS = {
    "save": "items turns truncated body_bytes changed_items",
    "reopen": "items turns truncated",
    "warm_read": "items turns truncated",
    "unchanged": "changed_items row_bytes",
    "patch": "changed_items row_bytes",
}
EXPECTED = {
    "wire": {(n, v) for n in ("3", "1000") for v in VIEWS},
    "offline": {(s,) for s in OFFLINE},
    "cache": {(n, s) for n in ("1", "10", "20") for s in CACHE},
}


def require(ok):
    if not ok:
        raise ValueError("invalid benchmark sample")


def key_for(kind, row):
    """Validate before exporting. Never copy arbitrary log fields into a spreadsheet."""
    fields = set(FIELDS[kind].split())
    if kind == "cache":
        require(row.get("stage") in CACHE)
        fields.update(CACHE_FIELDS[row["stage"]].split())
    require(set(row) == fields)
    for k, v in row.items():
        if k in ("stage", "view"):
            continue  # Checked against EXPECTED below.
        if k == "truncated":
            require(v in ("true", "false"))
        elif k == "allocated_bytes":
            require(v == "null" or re.fullmatch(r"-?[0-9]{1,20}", v))
        elif k.endswith("_ms"):
            require(re.fullmatch(r"[0-9]+(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?", v) and isfinite(float(v)))
        else:
            require(re.fullmatch(r"[0-9]{1,20}", v))
    if kind == "wire":
        count = 3 if row["total"] == "3" else (4 if row["view"] == "summary" else 20)
        output = 20 * 2 * 32768 if count == 20 else 0
        require(row["turns"] == str(count) and int(row["output_bytes"]) == output < int(row["rx_bytes"]))
        require(row["simulated_kib_s"] == "256" and row["rtt_ms"] == "150")
        return row["total"], row["view"]
    if kind == "offline":
        require(row["rpc_messages"] == "0")
        return row["stage"],
    if row["stage"] in ("patch", "unchanged"):
        require(int(row["changed_items"]) == int(row["stage"] == "patch"))
    return row["input_mib"], row["stage"]


def parse_run(lines):
    data = {k: {} for k in KINDS}
    for line in lines:
        match = re.search(r"\bRESULT (wire|offline|cache) (.*)", line)
        if not match:
            continue
        kind, text = match.groups()
        tokens = text.split()
        row = dict(pair.split("=", 1) for pair in tokens)
        require(len(tokens) == len(row))
        key = key_for(kind, row)
        require(key in EXPECTED[kind] and key not in data[kind])
        data[kind][key] = row
    require(all(data[k].keys() == EXPECTED[k] for k in KINDS))
    allocations = [row for k in ("wire", "cache") for row in data[k].values()]
    valid = all(row["allocated_bytes"].isdigit() for row in allocations)
    for row in allocations:
        row["allocated_raw_delta"] = row["allocated_bytes"]
        if not valid:
            row["allocated_bytes"] = "null"
    return data


def summary(runs):
    def times(kind, key, field):
        samples = [float(run[kind][key][field]) for run in runs]
        return dict(median=median(samples), minimum=min(samples), maximum=max(samples))
    return dict(samples=len(runs), invalid_allocation_runs=sum(
        run["wire"]["3", "full"]["allocated_bytes"] == "null" for run in runs),
        visible_ms={n + "_" + view: times("wire", (n, view), "visible_ms")
                    for n, view in sorted(EXPECTED["wire"])},
        offline_ms={s: times("offline", (s,), "elapsed_ms") for s in OFFLINE})


def export(runs, kind, api):
    rows = [dict(api=api, sample=i, **row) for i, run in enumerate(runs, 1) for row in run[kind].values()]
    writer = csv.DictWriter(sys.stdout, fieldnames=list(dict.fromkeys(k for row in rows for k in row)), lineterminator="\n")
    writer.writeheader()
    writer.writerows(rows)


def main():
    parser = SafeParser(description=__doc__)
    parser.add_argument("logs", type=Path, nargs="+")
    parser.add_argument("--csv", choices=KINDS, help="Write only this validated CSV table")
    parser.add_argument("--api", type=int, help="Android API level for CSV")
    opts = parser.parse_args()
    try:
        require(not opts.csv or opts.api is not None and 29 <= opts.api <= 999)
        runs = []
        seen = set()
        for path in opts.logs:
            with path.open(encoding="utf-8-sig", errors="replace") as source:
                require(path.resolve() not in seen)
                seen.add(path.resolve())
                runs.append(parse_run(source))
    except (ValueError, OSError):
        print(encoded(dict(ok=False, message="Check input files, measurement fields and run boundaries.")), file=sys.stderr)
        return 1
    if opts.csv:
        export(runs, opts.csv, opts.api)
    else:
        print(encoded(summary(runs)))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
