import unittest

from evalkit import stats


class StatsTest(unittest.TestCase):
    def test_wilson_known_values(self):
        low, high = stats.wilson(8, 10)
        self.assertAlmostEqual(0.4902, low, 4)
        self.assertAlmostEqual(0.9433, high, 4)
        self.assertEqual(0.0, stats.wilson(0, 10)[0])
        self.assertIsNone(stats.wilson(0, 0))

    def test_no_cases_is_not_zero(self):
        self.assertIsNone(stats.rate(0, 0)["rate"])

    def test_confusion_and_classes(self):
        pairs = [("A", "A"), ("A", "B"), ("B", "B"), ("C", "invalid")]
        self.assertEqual({"A": {"A": 1, "B": 1}, "B": {"B": 1}, "C": {"invalid": 1}}, stats.confusion(pairs))
        rows = stats.per_class(pairs)
        self.assertEqual((1.0, 0.5), (rows["A"]["precision"], rows["A"]["recall"]))
        self.assertEqual((None, 0), (rows["C"]["precision"], rows["C"]["f1"]))
        self.assertAlmostEqual((2 / 3 + 2 / 3 + 0) / 3, stats.macro_f1(pairs))

    def test_mcnemar(self):
        self.assertEqual(1.0, stats.mcnemar(0, 0))
        self.assertAlmostEqual(0.0625, stats.mcnemar(5, 0))
        self.assertAlmostEqual(0.6875, stats.mcnemar(2, 4))
        self.assertEqual(stats.mcnemar(2, 4), stats.mcnemar(4, 2))

    def test_auc_and_sweep(self):
        self.assertEqual(1.0, stats.auc([0.9, 0.8], [0.1]))
        self.assertEqual(0.5, stats.auc([0.5], [0.5]))
        self.assertIsNone(stats.auc([], [0.1]))
        self.assertEqual({"t": 0.5, "tp": 1, "fp": 1}, stats.threshold_sweep([0.9, 0.2], [0.5])[2])

    def test_percentile(self):
        self.assertEqual(2.5, stats.percentile([4, 1, 2, 3], 0.5))
        self.assertIsNone(stats.percentile([], 0.5))


if __name__ == "__main__":
    unittest.main()
