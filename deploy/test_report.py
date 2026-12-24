import unittest

from report import aggregate


def sample(i, n=250):
    return dict(job="trial", worker=i, scheduled=100, startMs=100000 + i % 200,
                target=n, responsive=n, active=n, complete=True, binary=True, seconds=60, errors=0,
                inputs=n*1800, frames=n*900, minFrames=900, gapsMs={"67": n*899})


class ReportTest(unittest.TestCase):
    def test_target_scale_synthetic(self):
        summary = aggregate((sample(i) for i in range(400)), 400, 250, 60, 100, "trial")
        self.assertEqual(summary["clients"], 100000)
        self.assertEqual(summary["intervals"], 89900000)
        self.assertEqual(summary["commonWindowMs"], 59801)
        self.assertEqual(summary["clientQuality"], "PASS")

    def test_tail_and_failing_worker_not_averaged(self):
        a, b = sample(0), sample(1)
        b["gapsMs"] = {"67": 221750, "130": 3000}
        result = aggregate([a, b], 2, 250, 60, 100, "trial")
        self.assertEqual(result["p99Ms"], 67)
        self.assertEqual(result["failedWorkers"], [1])
        self.assertEqual(result["clientQuality"], "FAIL")

    def test_missing_duplicates_mixed_or_truncated(self):
        a, b = sample(0), sample(1)
        changes = [dict(worker=0), dict(job="old"), dict(startMs=100251), dict(errors=1),
                   dict(active=249), dict(responsive=249), dict(gapsMs={"67": 25}), dict(complete=False)]
        for rows in [[a]] + [[a, dict(b, **change)] for change in changes]:
            with self.assertRaises(ValueError):
                aggregate(rows, 2, 250, 60, 100, "trial")
