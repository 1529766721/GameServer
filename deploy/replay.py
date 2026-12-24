"""Recompute the stored client percentiles, one window at a time."""
import json
from pathlib import Path

from report import aggregate


def replay(path):
    with path.open() as source:
        for line in source:
            run = json.loads(line)
            sample = run["sample"]
            result = aggregate([sample], 1, sample["target"], sample["seconds"], 0, "local")
            if result["p99Ms"] != run["p99Ms"]:
                raise ValueError("inconsistent archived percentile")
            per_user = run["snapshotBytes"] / sample["seconds"] / sample["target"]
            print(f'{result["clients"]} clients, {result["intervals"]} gaps, '
                  f'p99={result["p99Ms"]} ms, {per_user:.1f} bytes/s/player, '
                  f'client={result["clientQuality"]}, original test={run["quality"]}')


if __name__ == "__main__":
    replay(Path(__file__).resolve().parents[1] / "docs/07-samples.jsonl")
