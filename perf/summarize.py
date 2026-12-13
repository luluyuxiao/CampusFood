#!/usr/bin/env python3
"""Summarize JMeter CSV measurements and classify sold-out outcomes."""

import argparse
import csv
import json
import math
import statistics
from collections import Counter, defaultdict
from pathlib import Path


def percentile(values, fraction):
    return values[math.ceil(len(values) * fraction) - 1]


def summarize(rows):
    elapsed = sorted(int(row["elapsed"]) for row in rows)
    start = min(int(row["timeStamp"]) for row in rows)
    finish = max(int(row["timeStamp"]) + int(row["elapsed"]) for row in rows)
    timespan = max(1, finish - start)
    errors = sum(row["success"].lower() != "true" for row in rows)
    outcomes = Counter(row.get("businessCode") or row["responseCode"] for row in rows)
    groups = defaultdict(list)
    for row in rows:
        if row["success"].lower() == "true" and row.get("businessStatus") == "AVAILABLE":
            groups["available"].append(int(row["elapsed"]))
        elif row.get("businessCode") == "COUPON_SOLD_OUT":
            groups["soldOut"].append(int(row["elapsed"]))
    coupon_latency = {}
    for name, times in groups.items():
        times.sort()
        coupon_latency[name] = {"samples": len(times), "p95Ms": percentile(times, .95),
                                "meanMs": round(statistics.mean(times), 2)}
    return {
        **({"couponLatency": coupon_latency} if coupon_latency else {}),
        "samples": len(rows),
        "qps": round(len(rows) * 1000 / timespan, 2),
        "meanMs": round(statistics.mean(elapsed), 2),
        "p95Ms": percentile(elapsed, .95),
        "p99Ms": percentile(elapsed, .99),
        "minMs": elapsed[0],
        "maxMs": elapsed[-1],
        "elapsedMs": timespan,
        "errorRate": round(errors / len(rows), 5),
        "errors": errors,
        "httpStatuses": dict(Counter(row["responseCode"] for row in rows)),
        "businessOutcomes": dict(outcomes),
        "businessStatuses": dict(Counter(row["businessStatus"] for row in rows if row.get("businessStatus"))),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jtl", type=Path)
    args = parser.parse_args()
    grouped = defaultdict(list)
    with args.jtl.open(encoding="utf-8", newline="") as file:
        for row in csv.DictReader(file):
            grouped[row["label"]].append(row)
    if not grouped:
        parser.exit(1, "The JTL contains no samples. Check scenario, CSV credentials and the JMeter log.\n")
    print(json.dumps({label: summarize(rows) for label, rows in grouped.items()}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
