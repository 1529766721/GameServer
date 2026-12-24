import unittest
from bench import benchmark
from observe import manifest, summarize


class ServerChecks(unittest.TestCase):
    def test_distribution(self):
        row = dict(bootMillis=1234, inBattle=250, waiting=0, roomTicks=0, slowShards=0,
                   shardRounds=0, droppedInputs=0, snapshotPayloadBytes=0, failedSettlements=0)
        first = [row] * 400
        last = [dict(row, roomTicks=750, snapshotPayloadBytes=12000)] * 400
        self.assertEqual(summarize([first, last], 100000)["serverChecks"], "PASS")
        for update in (dict(inBattle=249), dict(droppedInputs=1), dict(failedSettlements=1)):
            changed = [dict(last[0], **update), *last[1:]]
            self.assertEqual(summarize([first, changed], 100000)["serverChecks"], "FAIL")
        with self.assertRaises(ValueError):
            summarize([first, [dict(row, bootMillis=8)] * 400], 100000)
        with self.assertRaises(ValueError):
            summarize([first, last[1:]], 100000)

    def test_observer_does_not_require_credentials(self):
        job = benchmark("arena:test", 400, 250, 123, 60)
        job["metadata"]["uid"] = "u"
        pod = manifest(job, 400, "python:test")["spec"]["template"]["spec"]
        self.assertFalse(pod["automountServiceAccountToken"])
        compile(pod["containers"][0]["command"][-1], "<observer>", "exec")
