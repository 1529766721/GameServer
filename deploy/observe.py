"""Generate a read-only, namespace-local observer Job for one indexed client Job."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import http.client
import json
import os
from pathlib import Path
import time


def read_zone(i):
    conn = http.client.HTTPConnection(f"arena-zone-{i}.arena-zone", 8080, timeout=2)
    try:
        conn.request("GET", "/metrics")
        response = conn.getresponse()
        if response.status != 200:
            raise ValueError(f"zone {i}: HTTP {response.status}")
        return json.load(response)
    finally:
        conn.close()


def summarize(samples, players):
    if len(samples) < 2 or not samples[0]:
        raise ValueError("not enough server samples")
    totals = []
    for rows in samples:
        if len(rows) != len(samples[0]):
            raise ValueError("zone count changed")
        totals.append(sum(row["inBattle"] for row in rows))
        for before, row in zip(samples[0], rows):
            if before["bootMillis"] != row["bootMillis"]:
                raise ValueError("zone restarted during measurement")
    result = dict(minInBattle=min(totals), maxInBattle=max(totals), samples=len(samples),
                  peakZonePlayers=max(row["inBattle"] for rows in samples for row in rows),
                  peakWaiting=max(sum(row["waiting"] for row in rows) for rows in samples))
    for key in ("droppedInputs", "slowShards", "shardRounds", "roomTicks",
                "failedSettlements", "snapshotPayloadBytes"):
        delta = [end[key] - begin[key] for begin, end in zip(samples[0], samples[-1])]
        if min(delta) < 0:
            raise ValueError("zone counter reset")
        result[key] = sum(delta)
    result["serverChecks"] = ("PASS" if min(totals) == max(totals) == players
                              and result["failedSettlements"] == result["droppedInputs"] == 0
                              and result["roomTicks"] > 0 and result["snapshotPayloadBytes"] > 0
                              else "FAIL")
    return result


def observe(config):
    start = config["scheduled"]
    if time.time() > start + 1:
        raise ValueError("missed observation start")
    last = config["seconds"] - 4
    samples = []
    with ThreadPoolExecutor(max_workers=32) as pool:
        for offset in [*range(1, last, 10), last]:
            time.sleep(max(0, start + offset - time.time()))
            samples.append(list(pool.map(read_zone, range(config["zones"]))))
    if time.time() >= start + config["seconds"]:
        raise ValueError("observation exceeded measurement window")
    result = dict(config, **summarize(samples, config["players"]))
    print("ARENA_ZONES " + json.dumps(result), flush=True)
    return 0 if result["serverChecks"] == "PASS" else 2


def manifest(job, zones, image):
    if (job["metadata"]["namespace"] != "arena-bench" or not 1 <= zones <= 1000
            or job["spec"]["completionMode"] != "Indexed"):
        raise ValueError("expected isolated indexed benchmark")
    worker = job["spec"]["template"]["spec"]["containers"][0]
    start = next(int(e["value"]) for e in worker["env"] if e["name"] == "BENCH_START")
    config = dict(job=job["metadata"]["uid"], zones=zones, scheduled=start,
                  seconds=int(worker["args"][2]), players=int(worker["args"][1]) * job["spec"]["completions"])
    if config["seconds"] < 10:
        raise ValueError("need at least 10 seconds")
    container = dict(name="observer", image=image, command=["python3", "-c", Path(__file__).read_text()],
                     env=[dict(name="ARENA_OBSERVE", value=json.dumps(config))],
                     resources={"requests": {"cpu": "250m", "memory": "128Mi"}},
                     securityContext={"runAsUser": 10001, "allowPrivilegeEscalation": False,
                                      "readOnlyRootFilesystem": True, "capabilities": {"drop": ["ALL"]}})
    pod = dict(automountServiceAccountToken=False, restartPolicy="Never", containers=[container])
    template = dict(metadata={"labels": {"app": "arena-observer"}}, spec=pod)
    return dict(apiVersion="batch/v1", kind="Job", metadata={"name": "arena-observer", "namespace": "arena-bench"},
                spec=dict(backoffLimit=0, activeDeadlineSeconds=3600, template=template))


if __name__ == "__main__":
    if "ARENA_OBSERVE" in os.environ:
        raise SystemExit(observe(json.loads(os.environ["ARENA_OBSERVE"])))
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("job", type=Path, help="live Job JSON including metadata.uid")
    parser.add_argument("--zones", required=True, type=int)
    parser.add_argument("--image", default="python:3.12-alpine")
    args = parser.parse_args()
    print(json.dumps(manifest(json.loads(args.job.read_text()), args.zones, args.image)))
