"""Offline rendering checks. Run with python -m unittest discover -s deploy."""
import unittest

from bench import benchmark
from cluster import manifest


class DeploymentTest(unittest.TestCase):
    def test_private_bench(self):
        docs = manifest("arena:test", 400, 64, bench=True)["items"]
        self.assertTrue(all(d["metadata"]["namespace"] == "arena-bench" for d in docs))
        zones = next(x["spec"] for x in docs if x["kind"] == "StatefulSet")
        edge = next(x["spec"] for x in docs if x["kind"] == "Deployment")
        env = zones["template"]["spec"]["containers"][0]["env"]
        secrets = [e["valueFrom"]["secretKeyRef"]["name"] for e in env if e["name"].startswith("DB_")
                   and "valueFrom" in e]
        self.assertEqual(secrets, ["arena-test-db"] * 3)
        routes = next(e["value"] for e in edge["template"]["spec"]["containers"][0]["env"]
                      if e["name"] == "ZONES").split(",")
        self.assertEqual(len(set(routes)), zones["replicas"])
        self.assertEqual(routes[-1], "arena-zone-399.arena-zone:9090")
        self.assertEqual(benchmark("arena:test", 400, 250, 123, 60)["spec"]["parallelism"], 400)

    def test_bounds(self):
        with self.assertRaises(ValueError):
            benchmark("arena:test", 401, 250, 123, 60)
        with self.assertRaises(ValueError):
            manifest("arena:test", 0, 1)
