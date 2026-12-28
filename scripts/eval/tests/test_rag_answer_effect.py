import re
import unittest
from collections import Counter

import rag_answer_effect as effect
from evalkit import load, rag


class SampleTest(unittest.TestCase):
    def test_the_strata_come_from_the_saved_ranking(self):
        sample = load.read_json(effect.SAMPLE)
        ranking = {c["query"]: c["arms"] for c in load.read_json(load.HERE / "results/ranking-synthetic-embedding-2.json")["cases"]}

        def stratum(query):
            without, reranked = (ranking[query][arm]["rank"] > 0 for arm in ("hybrid, alpha 0.65", "horizon, alpha 0.65: rerank@10"))
            return "moved" if without != reranked else "both" if without else "neither"
        self.assertEqual(sample["population"], dict(Counter(map(stratum, ranking))))
        self.assertEqual([], [c["query"] for c in sample["cases"] if stratum(c["query"]) != c["stratum"]])
        self.assertEqual({"moved": 24, "both": 36, "neither": 12}, dict(Counter(c["stratum"] for c in sample["cases"])))

    def test_no_question_gives_its_own_facts_away(self):
        for c in load.read_json(effect.SAMPLE)["cases"]:
            self.assertFalse(all(re.search(p, c["query"], re.I) for p in c["facts"]), c["query"])


class EffectTest(unittest.TestCase):
    def test_a_pair_with_an_unread_answer_does_not_count(self):
        sample = {"cases": [{"query": q, "stratum": "both"} for q in "abcd"]}
        table = effect.compare(sample, {"a": None, "b": "dato erróneo", "c": None, "d": rag.UNJUDGED}, {"a": "dato erróneo", "b": None, "c": None, "d": None})
        self.assertEqual({"both": {"wins": 1, "losses": 1, "with": 2, "without": 2, "n": 3}}, table)

    def test_each_stratum_weighs_what_it_weighs_in_the_population(self):
        point, (low, high) = effect.effect({"moved": 10, "both": 90}, {"moved": (5, 0, 10), "both": (0, 1, 30)}, draws=2000)
        self.assertAlmostEqual((10 * .5 - 90 / 30) / 100, point)
        self.assertTrue(low < point < high)


if __name__ == "__main__":
    unittest.main()
