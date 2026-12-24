"""Emit an isolated, explicitly requested Kubernetes benchmark job. No cluster access."""
import argparse
import json
import time


def benchmark(image, workers, players, start, seconds):
    if (not 1 <= workers <= 500 or not 10 <= players <= 500 or players % 10
            or players * workers > 100000 or not 10 <= seconds <= 600):
        raise ValueError("require 10..500 players per worker and at most 100000 total")
    # Use only in an isolated namespace with disposable accounts, never alongside live traffic.
    env = [{"name": "BENCH_NAMESPACE", "valueFrom": {"fieldRef": {"fieldPath": "metadata.namespace"}}},
           {"name": "BENCH_JOB", "valueFrom": {"fieldRef": {
               "fieldPath": "metadata.labels['batch.kubernetes.io/controller-uid']"}}},
           {"name": "BENCH_START", "value": str(start)}]
    container = dict(name="clients", image=image, env=env,
                     args=["robot", str(players), str(seconds), "3"],
                     resources={"requests": {"cpu": "2", "memory": "1Gi"}, "limits": {"memory": "2Gi"}},
                     securityContext={"runAsNonRoot": True, "allowPrivilegeEscalation": False})
    pod = dict(automountServiceAccountToken=False, restartPolicy="Never", containers=[container])
    return dict(apiVersion="batch/v1", kind="Job",
                metadata={"name": "arena-sample", "namespace": "arena-bench"},
                spec=dict(completionMode="Indexed", completions=workers, parallelism=workers, backoffLimit=0,
                          activeDeadlineSeconds=3600, template={"spec": pod}))


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--image", required=True)
    p.add_argument("--workers", type=int, required=True)
    p.add_argument("--players", type=int, required=True)
    p.add_argument("--start", type=int, required=True, help="common measurement start, Unix seconds")
    p.add_argument("--seconds", type=int, default=60)
    a = p.parse_args()
    if not 30 <= a.start - time.time() <= 1800:
        p.error("choose a start 30..1800 seconds in the future")
    print(json.dumps(benchmark(a.image, a.workers, a.players, a.start, a.seconds), indent=2))
