import unittest

from compare_runtime import parse, summary, WORKLOADS


class RuntimeComparisonTest(unittest.TestCase):
    def setUp(self):
        self.log = "\n".join(f"INSTRUMENTATION_STATUS: runtime_us={key}=10,1,7,9,1000"
                             for key in WORKLOADS) + "\nOK (1 test)\nINSTRUMENTATION_CODE: -1\n"

    def test_measurements_use_medians_and_keep_regressions(self):
        count, data = parse(self.log)
        self.assertEqual(count, 1)
        result = summary(data["gallery10"], [18] * 5)
        self.assertEqual(result["before_median_us"], 9)
        self.assertEqual(result["time_saved_percent"], -100)

    def test_incomplete_failed_or_mixed_runs_are_rejected(self):
        for bad in (self.log[:self.log.index("OK")], self.log.replace("OK", "FAILED"),
                    self.log.replace("10,1,", "1,", 1), self.log.replace("gallery10", "unknown"),
                    self.log + self.log, self.log.replace("history1000", "gallery10")):
            with self.assertRaises(ValueError):
                parse(bad)
