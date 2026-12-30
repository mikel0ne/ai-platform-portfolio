import unittest

import rag_judge_eval
import rag_relevance_exam as exam
from evalkit import load


class RelevanceExamTest(unittest.TestCase):
    def test_no_question_is_in_both_splits_and_every_fragment_exists(self):
        data = load.read_json(exam.CASES)
        questions = [{c["query"] for c in data["cases"] if c["split"] == split} for split in exam.SPLITS]
        self.assertEqual(len(set.union(*questions)), sum(map(len, questions)))
        self.assertTrue(all(ref in data["texts"] for c in data["cases"] for ref in c["chunks"]))

    def test_only_no_makes_an_answer_fail(self):
        unit = {"label": "PARTIAL", "said": {"b": "YES", "actual": "NO"}}
        self.assertTrue(exam.right(unit, "b"))
        self.assertFalse(exam.right(unit, "actual"))

    def test_the_question_in_use_is_one_the_exam_measured(self):
        self.assertEqual(exam.wordings()[exam.CHOSEN], rag_judge_eval.RELEVANCE)


if __name__ == "__main__":
    unittest.main()
