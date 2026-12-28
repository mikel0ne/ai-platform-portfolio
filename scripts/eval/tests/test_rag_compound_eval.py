import unittest

import rag_compound_eval as compound
from evalkit import load


def chunk(name):
    return {"title": "Doc", "source": f"docs/{name}.md", "section": name, "text": name}


CASE = {"query": "a y b", "parts": ["a", "b"], "source": "a.md", "sections": ["a"], "also": [{"source": "b.md", "sections": ["b"]}]}


class CompoundTest(unittest.TestCase):
    def test_the_half_that_wins_the_whole_question_does_not_hide_the_other(self):
        noise = [chunk(f"n{i}") for i in range(9)]
        found = {"a y b": [chunk("a"), *noise], "a": [chunk("a"), *noise], "b": [*noise, chunk("b")]}

        def rerank(query, chunks):
            return sorted(chunks, key=lambda c: c["section"] != query[0])
        arms = {arm: compound.covered(CASE, chunks) for arm, chunks in compound.designs(CASE, found.get, rerank).items()}
        self.assertEqual([True, False], arms["deployed"])
        self.assertEqual([True, True], arms["split"])
        self.assertEqual([True, True], arms["missing parts"])

    def test_nothing_is_searched_again_when_both_halves_are_there(self):
        both = [chunk("a"), chunk("b")]
        self.assertEqual(both, compound.designs(CASE, lambda q: both, lambda q, chunks: list(chunks))["missing parts"])

    def test_the_joined_questions_name_two_different_sections(self):
        cases = list(compound.joined())
        self.assertEqual(compound.JOINED, len(cases))
        self.assertEqual([], [c["query"] for c in cases if (c["source"], c["sections"]) == (c["also"][0]["source"], c["also"][0]["sections"])])

    def test_the_written_questions_are_the_saved_ones(self):
        saved = [c["query"] for c in load.read_json(compound.RESULT)["cases"]]
        written = [c["query"] for c in load.read_json(compound.RESOURCES / "rag-golden-compound.json")]
        self.assertEqual(written + [c["query"] for c in compound.joined()], saved)


if __name__ == "__main__":
    unittest.main()
