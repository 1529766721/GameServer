"""Merge one isolated Job's ARENA_SAMPLE log lines. No cluster credentials needed."""
from collections import Counter
import argparse
import json
from pathlib import Path


def percentile(buckets, pct):
    left = (sum(buckets.values()) * pct + 99) // 100
    for ms, count in sorted(buckets.items()):
        left -= count
        if left <= 0:
            return ms
    raise ValueError("empty interval histogram")


def aggregate(samples, workers, players, seconds, start, job):
    if not job or min(workers, players, seconds) <= 0 or start < 0:
        raise ValueError("invalid job parameters")
    seen, starts, failed = set(), [], []
    gaps = Counter()
    total_inputs = total_frames = 0
    for row in samples:
        idx = row["worker"]
        if type(idx) is not int or not 0 <= idx < workers or idx in seen:
            raise ValueError(f"invalid or duplicate worker {idx}")
        seen.add(idx)
        if (row["job"] != job or row["scheduled"] != start or row["seconds"] != seconds
                or row["target"] != players or row["binary"] is not True):
            raise ValueError(f"worker {idx}: incompatible measurement")
        if (row["complete"] is not True or row["errors"] != 0 or row["active"] != players
                or row["minFrames"] < 1 or row["minFrames"] * players > row["frames"]):
            raise ValueError(f"worker {idx}: incomplete traffic")
        if start and not 0 <= row["startMs"] - start * 1000 <= 250:
            raise ValueError(f"worker {idx}: clock outside sample window")
        if start and row.get("responsive") != players:
            raise ValueError(f"worker {idx}: missing or stalled input confirmations")
        starts.append(row["startMs"])
        buckets = {int(ms): n for ms, n in row["gapsMs"].items()}
        if (any(ms < 0 or ms > 30000 or type(n) is not int or n <= 0
                for ms, n in buckets.items()) or sum(buckets.values()) != row["frames"] - players):
            raise ValueError(f"worker {idx}: inconsistent histogram")
        if (row["inputs"] < 29.5 * players * seconds or row["minFrames"] < 14.5 * seconds
                or not 0 < percentile(buckets, 99) <= 100):
            failed.append(idx)
        gaps.update(buckets)
        total_inputs += row["inputs"]
        total_frames += row["frames"]
    if len(seen) != workers:
        raise ValueError(f"missing workers: {sorted(set(range(workers)) - seen)}")
    skew = max(starts) - min(starts)
    if skew > 250 or (not start and workers > 1):
        raise ValueError("unsynchronised run")
    player_seconds = workers * players * seconds
    return dict(job=job, workers=workers, clients=workers * players,
                responsive=workers * players if start else None, commonWindowMs=seconds * 1000 - skew, intervals=sum(gaps.values()),
                inputHz=round(total_inputs / player_seconds, 3),
                snapshotHz=round(total_frames / player_seconds, 3),
                p50Ms=percentile(gaps, 50), p95Ms=percentile(gaps, 95), p99Ms=percentile(gaps, 99),
                failedWorkers=sorted(failed), clientQuality="FAIL" if failed else "PASS")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("spec", type=Path, help="rendered Job JSON")
    parser.add_argument("logs", type=Path, help="all worker logs from that Job")
    parser.add_argument("--uid", required=True, help="expected Job UID")
    parser.add_argument("--observer", type=Path, help="observer Job logs, required for combined checks")
    args = parser.parse_args()
    spec = json.loads(args.spec.read_text())["spec"]
    container = spec["template"]["spec"]["containers"][0]
    start = next(int(e["value"]) for e in container["env"] if e["name"] == "BENCH_START")
    with args.logs.open() as f:
        records = (json.loads(line.split("ARENA_SAMPLE ", 1)[1]) for line in f if "ARENA_SAMPLE " in line)
        result = aggregate(records, spec["completions"], int(container["args"][1]),
                           int(container["args"][2]), start, args.uid)
    if args.observer:
        rows = [json.loads(line.split("ARENA_ZONES ", 1)[1])
                for line in args.observer.read_text().splitlines() if "ARENA_ZONES " in line]
        if len(rows) != 1:
            raise ValueError("expected exactly one server report")
        row = rows[0]
        if (row["job"] != args.uid or row["scheduled"] != start or row["players"] != result["clients"]
                or row["seconds"] != int(container["args"][2])):
            raise ValueError("observer belongs to a different run")
        result["server"] = row
        result["combinedChecks"] = ("PASS" if not result["failedWorkers"]
                                    and row["serverChecks"] == "PASS" else "FAIL")
        print(json.dumps(result, indent=2))
        return 0 if result["combinedChecks"] == "PASS" else 2
    print(json.dumps(result, indent=2))
    return 2 if result["failedWorkers"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
