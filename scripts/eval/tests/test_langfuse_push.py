import unittest

import langfuse_push as push

DATASET = {"id": "ds", "projectId": "pr"}
RECORD = {"app": "autoops", "component": "rag-hard", "run": "Después, gemini", "date": "2026-12-24", "model": "gemini", "case": "¿Puerto?", "category": "exact-value", "tags": ["hard"],
          "input": "¿Puerto?", "expected": "infra/INFRA.md", "output": "5432", "ms": 1500, "fail": "dato erróneo", "severe": True, "stages": {"rag_found": True, "rag_facts": False}}


class PushTest(unittest.TestCase):
    def test_the_same_case_always_gets_the_same_ids(self):
        first, again = (push.span_of(RECORD, 3, DATASET) for _ in range(2))
        self.assertEqual(first, again)
        self.assertEqual([s["id"] for s in push.scores_of(RECORD, first[0])], [s["id"] for s in push.scores_of(RECORD, again[0])])
        self.assertNotEqual(first[0], push.span_of({**RECORD, "run": "Antes, gemini"}, 3, DATASET)[0])
        self.assertEqual((32, 16), (len(first[0]), len(first[1]["spanId"])))

    def test_scores_average_to_a_percentage(self):
        scores = {s["name"]: s for s in push.scores_of(RECORD, "t")}
        self.assertEqual((0, "dato erróneo", 100, 0), tuple(scores[n]["value"] for n in ("eval_correct", "eval_failure", "rag_found", "rag_facts")))
        self.assertIn("se esperaba infra/INFRA.md", scores["eval_correct"]["comment"])
        self.assertTrue(all(s["id"] and s["traceId"] == "t" for s in scores.values()))

    def test_the_span_lasts_what_the_answer_took(self):
        span = push.span_of(RECORD, 0, DATASET)[1]
        self.assertEqual(1_500_000_000, int(span["endTimeUnixNano"]) - int(span["startTimeUnixNano"]))

    def test_the_experiment_id_is_the_one_of_the_official_sdk(self):
        self.assertEqual(push.hashlib.sha256(b'["langfuse-experiment-v1","pr","ds","run"]').hexdigest()[:16], push.digest_experiment(DATASET, "run"))


if __name__ == "__main__":
    unittest.main()
