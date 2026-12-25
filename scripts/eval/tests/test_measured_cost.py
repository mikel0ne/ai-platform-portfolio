import unittest

import measured_cost


def call(model="gemini", usage=None, prices=("2e-7", "1e-6"), level="DEFAULT", **meta):
    return {"environment": "sdk-experiment", "model": model, "level": level, "usageDetails": usage or {"input": 1000, "output": 10, "total": 1100},
            "inputPrice": prices and prices[0], "outputPrice": prices and prices[1], "metadata": {"role": "router", "cache": "MISS", "attributes.langfuse.experiment.name": "run", **meta}}


class MeasuredCostTest(unittest.TestCase):
    def test_thinking_is_billed_as_output_whether_or_not_it_was_reported_apart(self):
        rows = [call(), call(usage={"input": 1000, "output": 10, "output_reasoning": 90, "total": 1100})]
        [row] = measured_cost.summary(rows)
        self.assertEqual((2, 2000, 200), (row["calls"], row["input"], row["output"]))
        self.assertAlmostEqual(2 * (1000 * 2e-7 + 100 * 1e-6), row["cost"])

    def test_failed_calls_and_cache_hits_do_not_count(self):
        self.assertEqual([], measured_cost.summary([call(level="ERROR"), call(cache="HIT"), call(usage={"input": 0, "output": 0, "total": 0})]))

    def test_a_model_without_a_price_is_said_so_instead_of_costing_nothing(self):
        clef, unknown = (measured_cost.summary([call(model=m, usage={"input": 1000, "output": 0, "total": 1000}, prices=None)]) for m in ("clef-2", "other"))
        self.assertAlmostEqual(0.24e-3, clef[0]["cost"])
        self.assertIsNone(unknown[0]["cost"])
        self.assertIn("sin precio", measured_cost.table(unknown))

    def test_calls_are_grouped_by_run_model_and_role(self):
        rows = measured_cost.summary([call(), call(role="responder"), call(model="other"), {**call(), "metadata": {"role": "router"}, "environment": "conversation-eval"}])
        self.assertEqual([("conversation-eval", "gemini", "router"), ("run", "gemini", "responder"), ("run", "gemini", "router"), ("run", "other", "router")],
                         [(r["run"], r["model"], r["role"]) for r in rows])


if __name__ == "__main__":
    unittest.main()
