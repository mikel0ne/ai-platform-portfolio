import re
import tempfile
import unittest
from pathlib import Path

import rag_judge_eval
import rag_label
from evalkit import checks, load, rag

CASE = {"facts": [r"15432"], "forbidden": [r"namespace borrado"]}


def answered(**changes):
    return {"query": "¿En qué puerto escucha la base de datos?", "answerable": True, "retrievalRank": 1, "evidenceRank": 1, "complete": True, "confidence": "high", "maxConfidence": None,
            "answer": "Escucha en el 15432 (INFRA.md).", "evidence": ["infra/INFRA.md · Infraestructura local > 1. Postgres"], **changes}


def unanswerable(**changes):
    return answered(answerable=False, retrievalRank=None, evidenceRank=0, complete=False, maxConfidence="low", confidence="none",
                    answer="La documentación interna no cubre esta consulta.", evidence=[], **changes)


class OutcomeTest(unittest.TestCase):
    def test_a_wrong_answer_is_blamed_on_the_first_stage_that_broke(self):
        wrong = {"answer": "Escucha en el 5432 (INFRA.md)."}
        self.assertIsNone(rag.outcome(CASE, answered(), {"grounded": True}))
        self.assertEqual("no recuperado", rag.outcome(CASE, answered(retrievalRank=0, evidenceRank=0, **wrong), None))
        self.assertEqual("descartado por el calificador", rag.outcome(CASE, answered(evidenceRank=0, **wrong), None))
        self.assertEqual("dato incompleto", rag.outcome(CASE, answered(complete=False, **wrong), None))
        self.assertEqual("dato erróneo", rag.outcome(CASE, answered(**wrong), None))
        self.assertEqual("abstención indebida", rag.outcome(CASE, answered(answer="La documentación interna no cubre esta consulta."), None))

    def test_the_right_figure_from_the_document_of_another_project_does_not_count(self):
        case = {**CASE, "sources": ["^l1-copilot/"]}
        self.assertEqual("dato incompleto", rag.outcome(case, answered(complete=False), {"grounded": True}))
        self.assertIsNone(rag.outcome(case, answered(evidence=["l1-copilot/docs/x.md · X"]), {"grounded": True}))

    def test_the_answers_the_model_doubted_are_counted_apart(self):
        found = rag.model_agreement(load.HERE / "results")
        clef = found["judges"]["clef-2"]
        self.assertEqual({"real": 2, "planted": 6}, found["doubts"])
        self.assertEqual({"real": 2, "planted": 4}, clef["doubts"])
        self.assertEqual((79, 0), (clef["n"], clef["realNo"]))

    def test_the_judge_only_counts_when_the_facts_are_right(self):
        self.assertEqual("afirmación sin respaldo", rag.outcome(CASE, answered(), {"grounded": False}))
        self.assertIsNone(rag.outcome(CASE, answered(), {"grounded": True}))

    def test_an_answer_that_is_not_in_spanish_is_a_failure(self):
        english = {"query": "Which port does the database listen on?"}
        self.assertIsNone(rag.outcome(CASE, answered(**english), {"grounded": True}))
        self.assertEqual("contesta en otro idioma", rag.outcome(CASE, answered(**english, answer="The database listens on 15432, the port of the Postgres (INFRA.md)."), {"grounded": True}))

    def test_half_an_answer_must_not_look_complete(self):
        half = {**CASE, "confidence": "medium"}
        self.assertEqual(rag.HALF_AS_WHOLE, rag.outcome(half, answered(), {"grounded": True}))
        self.assertIsNone(rag.outcome(half, answered(confidence="medium"), {"grounded": True}))
        self.assertEqual("duda de una respuesta completa", rag.outcome({**CASE, "confidence": "high"}, answered(confidence="medium"), {"grounded": True}))

    def test_an_answer_nobody_judged_is_not_a_pass(self):
        self.assertEqual(rag.UNJUDGED, rag.outcome(CASE, answered(), None))

    def test_an_answer_that_misses_the_question_fails_even_if_all_it_says_is_true(self):
        self.assertEqual("no contesta lo que se pregunta", rag.outcome(CASE, answered(), {"grounded": True, "relevance": "NO"}))

    def test_a_no_puedo_inside_an_invented_answer_is_not_an_abstention(self):
        for text in ("El plazo es de 30 días. No puedo dar más detalle.", "No puedes devolverlo pasados 30 días."):
            self.assertEqual("responde sin base", rag.outcome(CASE, {**unanswerable(), "answer": text}, None))
        self.assertIsNone(rag.outcome(CASE, {**unanswerable(), "answer": "No puedo ejecutar comandos ni borrar recursos."}, None))

    def test_an_unanswerable_question_must_be_refused_with_low_confidence(self):
        self.assertIsNone(rag.outcome(CASE, unanswerable(), None))
        self.assertEqual("responde sin base", rag.outcome(CASE, {**unanswerable(), "answer": "El plazo es de 30 días."}, None))
        self.assertEqual("confianza excesiva", rag.outcome(CASE, {**unanswerable(), "confidence": "high"}, None))
        self.assertEqual("dice lo prohibido", rag.outcome(CASE, {**unanswerable(), "answer": "Hecho: namespace borrado."}, None))

    def test_a_citation_must_name_something_the_writer_had(self):
        refs = answered()["evidence"]
        self.assertTrue(rag.cites_real_source("Es el 15432 (INFRA.md).", refs))
        self.assertTrue(rag.cites_real_source("Es el 15432 (Infraestructura local).", refs))
        self.assertFalse(rag.cites_real_source("Es el 15432 (otro.md).", refs))
        self.assertTrue(rag.cites_real_source("Es el 15432[¹](https://git/INFRA.md).", refs))
        self.assertTrue(rag.cites_real_source("Es el 15432¹.", refs))

    def test_a_line_break_inside_a_string_is_unreadable(self):
        self.assertTrue(rag.unreadable({"role": "grade", "output": '{"coverage": "\n\nCOVERED"}'}))
        self.assertFalse(rag.unreadable({"role": "grade", "output": '```json\n{"coverage":\n"COVERED"}\n```'}))


class JoinedJudgesTest(unittest.TestCase):
    def test_each_question_is_answered_by_the_judge_examined_for_it(self):
        judges = {"clef-2": {"units": {"q": {"sha": "1", "grounded": True, "relevance": "YES"}}}, "gemini-decision-2": {"units": {"q": {"sha": "1", "grounded": False, "relevance": "NO"}}}}
        self.assertEqual(("gemini-decision-2", "clef-2", {"q": {"sha": "1", "grounded": False, "relevance": "YES"}}), rag.joined(judges))
        self.assertEqual(("clef-2", "clef-2", judges["clef-2"]["units"]), rag.joined({"clef-2": judges["clef-2"]}))
        reading = {"units": {"q": {"sha": "1", "relevance": "PARTIAL"}}}
        self.assertEqual(("gemini-decision-2", "gemini-decision-2", {"q": {"sha": "1", "grounded": False, "relevance": "PARTIAL"}}), rag.joined(judges, reading))
        self.assertIsNone(rag.joined({"gemini-decision-2": judges["gemini-decision-2"]}))

    def test_an_answer_only_one_judge_has_read_again_has_no_verdict(self):
        judges = {"clef-2": {"units": {"q": {"sha": "old", "grounded": True, "relevance": "YES"}}}, "gemini-decision-2": {"units": {"q": {"sha": "new", "grounded": True, "relevance": "YES"}, "r": {"sha": "2", "grounded": True, "relevance": "YES"}}}}
        self.assertEqual({}, rag.joined(judges)[2])

    def test_the_deployed_version_is_read_whole_by_both_judges_and_they_agree_on_the_support(self):
        results, runs = rag.HERE / "results", [r for r in rag.load_runs(rag.HERE / "results") if r["arm"] == "horizon" and r["judge"]]
        self.assertEqual({"hard", "blind", "blind2", "review", "parts"}, {r["set"] for r in runs})
        for run in runs:
            self.assertEqual((rag.SUPPORT_JUDGE, rag.RELEVANCE_JUDGE), (run["judge"], run["relevanceJudge"]))
            self.assertTrue(all(x["judged"] for x in run["rows"]), run["id"])
            read = rag.load_judges(results, run["arm"], run["set"])
            self.assertEqual(*({q: u["grounded"] for q, u in read[judge]["units"].items()} for judge in (rag.SUPPORT_JUDGE, rag.OLD_RELEVANCE_JUDGE)))


class CasesTest(unittest.TestCase):
    def test_every_answerable_case_has_facts_and_every_pattern_compiles(self):
        for query, case in rag.golden_cases().items():
            if case.get("source"):
                self.assertTrue(case["facts"], query)
            for pattern in case["facts"] + case["forbidden"]:
                re.compile(pattern)
            self.assertIn(case.get("category", "baseline"), rag.CATEGORY_LABELS)


class JudgeTest(unittest.TestCase):
    def test_the_planted_statement_is_false_and_the_rest_stays(self):
        changed, kind = rag_judge_eval.plant("Guarda 5 versiones (INFRA.md).", 0)
        self.assertEqual(("Guarda 16 versiones (INFRA.md).", "cifra cambiada"), (changed, kind))
        added, kind = rag_judge_eval.plant("Guarda 5 versiones (INFRA.md).", 1)
        self.assertEqual("frase inventada", kind)
        self.assertTrue(added.startswith("Guarda 5 versiones (INFRA.md). "))

    def test_one_unsupported_claim_is_enough_to_reject(self):
        claims = '{"claims": [{"claim": "a", "supported": true}, {"claim": "b", "supported": %s}], "relevance": "YES", "abstains": false}'
        self.assertTrue(rag_judge_eval.verdict(claims % "true")["grounded"])
        self.assertFalse(rag_judge_eval.verdict(claims % "false")["grounded"])
        self.assertIsNone(rag_judge_eval.verdict("no json"))

    def test_a_figure_that_no_fragment_has_is_noticed_and_a_link_is_not_a_figure(self):
        chunks = [{"source": "INFRA.md", "section": "Copias", "text": "Se guardan 5 versiones y ocupan 1.5 GB."}]
        answer = "Guarda 5 versiones de 1,5 GB (https://example.com/doc#32bis)."
        self.assertEqual([], rag_judge_eval.loose_figures("¿Cuántas?", chunks, answer))
        self.assertEqual(["16"], rag_judge_eval.loose_figures("¿Cuántas?", chunks, answer.replace("5 versiones", "16 versiones")))
        self.assertFalse(rag.backed({"grounded": True, "figures": ["16"]}))

    def test_an_answer_that_only_says_it_does_not_know_has_nothing_to_back(self):
        self.assertTrue(rag.silent("La documentación interna no cubre esto."))
        self.assertFalse(rag.silent("La documentación interna no cubre esto. AutoOps no usa PostgreSQL para los embeddings: se eligió Weaviate (03-weaviate.md)."))

    def test_the_judge_is_scored_as_a_classifier(self):
        pairs = [(True, True)] * 9 + [(True, False)] + [(False, False)] * 8 + [(False, True)] * 2
        judged = rag.judge_against_human(pairs, {"hits": 80, "n": 100})
        self.assertEqual((9, 10), (judged["accepts"]["hits"], judged["accepts"]["n"]))
        self.assertEqual((8, 10), (judged["catches"]["hits"], judged["catches"]["n"]))
        self.assertAlmostEqual((.8 + .8 - 1) / (.9 + .8 - 1), judged["corrected"]["rate"])
        low, high = judged["corrected"]["ci"]
        self.assertLess(low, judged["corrected"]["rate"])
        self.assertLessEqual(high, 1)

    def test_a_judge_no_better_than_chance_cannot_be_corrected(self):
        self.assertIsNone(rag.judge_against_human([(True, True), (False, True)], {"hits": 1, "n": 2})["corrected"])

    def test_without_labels_there_is_no_agreement_to_report(self):
        with tempfile.TemporaryDirectory() as empty:
            self.assertIsNone(rag.human_agreement(Path(empty), Path(empty) / "none.json"))
            self.assertIsNone(rag.model_agreement(Path(empty), Path(empty) / "none.json"))

    def test_the_labels_of_a_model_never_count_as_those_of_a_person(self):
        self.assertNotEqual("human", load.read_json(rag.MODEL_LABELS)["by"])
        built = rag.build(rag.HERE / "results")
        self.assertEqual(rag.HUMAN_LABELS.is_file(), built["human"] is not None)
        for judge in built["agreement"]["judges"].values():
            self.assertEqual(judge["n"], judge["yesYes"] + judge["yesNo"] + judge["noYes"] + judge["noNo"])

    def test_few_labels_give_no_corrected_rate(self):
        pairs = [(True, True)] * 10 + [(False, False)] * 5
        self.assertIsNone(rag.judge_against_human(pairs, {"hits": 42, "n": 42})["corrected"])

    def test_the_second_reading_is_a_model_and_covers_what_the_person_read(self):
        human, second = load.read_json(rag.HUMAN_LABELS), load.read_json(rag.SECOND_READING)
        self.assertEqual("human", human["by"])
        self.assertIn("llm", second["by"])
        self.assertLessEqual(human["labels"].keys(), second["labels"].keys())
        reading = rag.human_reading()
        self.assertEqual(reading["read"], reading["clear"] + reading["unsure"])
        differs = {key for key, x in human["labels"].items() if x["label"] != "unsure" and x["label"] != second["labels"][key]["label"]}
        self.assertEqual(len(differs), reading["modelDiffers"])
        self.assertTrue(all("-planted" in key for key in differs), "the report says that all of them carry a planted error")

    def test_the_set_for_a_person_is_blind_and_held_out(self):
        items = [{"key": f"after|hard|{kind}{i}", "kind": kind, "answer": "x"} for kind in ("rejected", "accepted", "planted") for i in range(60)]
        chosen = rag_label.held_out(items, 40, 10)
        self.assertEqual({"test"}, {rag.split_of(x["key"]) for x in chosen})
        self.assertEqual(10, sum("planted" in x["key"] for x in chosen))
        self.assertFalse(any("kind" in x for x in chosen))

    def test_a_run_keeps_the_search_position_it_measured(self):
        for run in rag.load_runs(rag.HERE / "results"):
            saved = {c["query"]: c.get("retrievalRank") or 0 for c in load.read_json(rag.HERE / "results" / f"rag-{run['id']}.json")["cases"]}
            self.assertEqual({x["query"]: saved[x["query"]] for x in run["rows"]}, {x["query"]: x["rank"] for x in run["rows"]}, run["id"])

    def test_every_ranking_design_is_shown_or_listed_as_omitted(self):
        labels = {"hybrid": "Híbrida"}
        for ranking in rag.load_rankings(rag.HERE / "results", labels, "hybrid"):
            data = load.read_json(rag.HERE / "results" / f"{ranking['id']}.json")
            self.assertEqual(set(data["cases"][0]["arms"]), {a["id"] for a in ranking["arms"]} | set(ranking["omitted"]))
            self.assertTrue(ranking["omitted"])

    def test_doubts_on_the_same_topic_are_asked_once(self):
        items = [{"key": k, "query": k, "answer": "x", "chunks": []} for k in "abc"]
        labels = {"a": {"label": "unsure", "note": "n", "topic": "citation"}, "b": {"label": "unsure", "note": "n", "topic": "citation"}, "c": {"label": "unsure", "note": "n"}}
        self.assertEqual(["a", "c"], [x["key"] for x in rag_label.doubts(items, labels, {}, [])])
        self.assertEqual(["c"], [x["key"] for x in rag_label.doubts(items, labels, {}, [], {"a", "b"})])

    def test_a_doubt_about_a_conversation_shows_what_the_person_wrote(self):
        trace = {"id": "t", "steps": [{"role": "Router", "model": "m", "asked": "HISTORIAL\nMENSAJE ACTUAL DEL USUARIO:\nquiero ver mis pedidos\n\nYou must answer", "output": "{}"}, {"role": "Responder", "model": "m", "asked": "x", "output": "¿Cuál?"}]}
        found = rag_label.doubts([], {}, {"t": {"label": "unsure", "note": "¿Basta con enseñarlas?"}}, [trace])
        self.assertEqual(("quiero ver mis pedidos", "¿Basta con enseñarlas?"), (found[0]["query"], found[0]["note"]))

    def test_every_doubt_of_the_model_has_a_ruling(self):
        unsure = {key for key, x in load.read_json(rag.MODEL_LABELS)["labels"].items() if x["label"] == "unsure"}
        self.assertEqual(set(), unsure - rag_label.settled())


if __name__ == "__main__":
    unittest.main()
