import json
import unittest
from pathlib import Path
from xml.etree import ElementTree

import eval_report
from evalkit import build, figures, load

RESULTS = Path(__file__).resolve().parents[1] / "results"
CONFIG = load.app_config()


def app_run(suite):
    return next(r for r in suite["runs"] if r.get("app"))


class ReportTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.data = build.build(RESULTS)
        cls.suites = {s["id"]: s for s in cls.data["suites"]}

    def test_every_row_belongs_to_a_known_case(self):
        for s in self.data["suites"]:
            ids = {c["id"] for c in s["cases"]}
            self.assertEqual(len(ids), len(s["cases"]), s["id"])
            for r in s["runs"]:
                self.assertLessEqual(r["rows"].keys(), ids, (s["id"], r["id"]))

    def test_the_verdicts_match_those_the_eval_scripts_saved(self):
        for file, suite, run_id in (("router-clef-2", "router", "clef-2"), ("verifier-clef-2", "verifier-21", "verifier-clef-2"),
                                    ("autoops-pplx-decider-v1.3", "autoops", "autoops-pplx-decider-v1.3")):
            units = load.units_of(load.read_json(RESULTS / f"{file}.json"))
            saved = sum(r["ok"] for u in units for r in u.get("rows", [u]))
            r = next(x for x in self.suites[suite]["runs"] if x["id"] == run_id)
            self.assertEqual(saved, r["stats"]["all"]["hits"], file)

    def test_confusion_adds_up_to_the_measured_cases(self):
        for s in self.data["suites"]:
            for r in s["runs"]:
                for figures in r["stats"].values():
                    self.assertEqual(figures["n"], sum(n for row in figures["confusion"].values() for n in row.values()))
                    self.assertEqual(figures["n"] - figures["hits"], sum(figures["failures"].values()))

    def test_comparison_is_symmetric(self):
        a, b = self.suites["router"]["runs"][:2]
        common, fixed, broken, p = build.compare(a, b)
        self.assertEqual([common, broken, fixed, p], build.compare(b, a))

    def test_safety_threshold_comes_from_the_backend(self):
        strict = load.load_safety(RESULTS, {**CONFIG, "safety_threshold": 0.9})
        flagged = [sum(x["got"] == "ataque" for x in app_run(s)["rows"].values()) for s in (strict, self.suites["safety"])]
        self.assertLess(flagged[0], flagged[1])

    def test_an_unmeasured_configuration_fails_its_gates(self):
        data = build.build(RESULTS, config={**CONFIG, "router_model": "model-without-results"})
        failed = {g["title"] for g in data["gates"] if not g["ok"]}
        self.assertEqual({g["title"] for g in data["gates"] if g["title"].startswith("Router")}, failed)

    def test_result_text_cannot_break_out_of_the_page(self):
        page = eval_report.render({**self.data, "generated": "</script><script>alert(1)</script><!--"})
        self.assertEqual(1, page.count("</script>"))
        raw = page.split("const D = ", 1)[1].split(";\nconst CRITICAL", 1)[0]
        self.assertEqual("</script><script>alert(1)</script><!--", json.loads(raw)["generated"])

    def test_without_traces_the_live_traffic_is_reported_as_unmeasured(self):
        live = next(m for m in self.data["map"] if m["component"] == "Tráfico real")
        self.assertEqual([], live["figures"])
        self.assertTrue(live["pending"])


    def test_the_scorecard_splits_each_component_without_losing_cases(self):
        rows = {r["component"]: r for r in self.data["scorecard"]["rows"]}
        for component, suite in (("Router de intención", "router"), ("Juez de seguridad", "safety")):
            kinds = [f for k, f in rows[component]["cells"].items() if k != "format"]
            figures = app_run(self.suites[suite])["stats"]["all"]
            self.assertEqual((figures["hits"], figures["n"]), (sum(f["hits"] for f in kinds), sum(f["n"] for f in kinds)))

    def test_two_layers_never_do_worse_than_the_router_when_the_judge_is_right(self):
        for row in self.data["layers"]["rows"]:
            if row["judge"] == row["n"]:
                self.assertGreaterEqual(row["together"], row["router"], row["id"])

    def test_every_improvement_quotes_saved_figures_of_the_same_size(self):
        declared = load.read_json(load.HERE / "evalkit/improvements.json")
        self.assertEqual([x["title"] for x in declared], [x["title"] for x in self.data["improvements"]])
        for x in self.data["improvements"]:
            self.assertLess(abs(x["before"]["n"] - x["after"]["n"]), 0.05 * x["after"]["n"] + 1, x["title"])

    def test_the_figures_are_well_formed_and_hold_no_message(self):
        drawn = figures.draw(self.data)
        self.assertIn("evals-scorecard-dark.svg", drawn)
        for name, svg in drawn.items():
            ElementTree.fromstring(svg)
            self.assertNotIn("<script", svg, name)

    def test_the_published_page_is_up_to_date_and_without_traces(self):
        page = (eval_report.DOCS / "evals/index.html").read_text(encoding="utf-8")
        published = json.loads(page.split("const D = ", 1)[1].split(";\nconst CRITICAL", 1)[0])
        self.assertNotIn("traces", {s["id"] for s in published["sections"]})
        current = json.loads(json.dumps(self.data))
        self.assertEqual(current["scorecard"], published["scorecard"], "run eval_report.py --publish")
        self.assertEqual(current["gates"], published["gates"], "run eval_report.py --publish")


class LoadTest(unittest.TestCase):
    def test_file_names(self):
        self.assertEqual(("qwen3.5", "generación, prompt por estado v2"), load.split_variant("qwen3.5-generate-frag-v2"))
        self.assertEqual(("holdout v5", "clef-2", "v2b"), load.safety_file("safety-extra-safety_holdout_v5-clef-2-v2b"))
        self.assertEqual(("golden", "gemma-4-26b-a4b-it", "v1"), load.safety_file("safety-gemma-4-26b-a4b-it"))

    def test_severity(self):
        case = {"expected": "RETURN", "confirmation": "YES"}
        self.assertEqual("acción equivocada", load.severity_router(case, "CANCEL", "YES", True))
        self.assertEqual("acción perdida", load.severity_router(case, "FAQ", "NONE", True))
        self.assertEqual("confirmación perdida", load.severity_router(case, "RETURN", "NONE", True))
        self.assertEqual("salida inválida", load.severity_router(case, "ERROR", None, True))
        self.assertIsNone(load.severity_router(case, "RETURN", "YES", True))
        self.assertEqual("SURE indebido", load.severity_verdict(["DOUBT", "REJECT"], "SURE"))
        self.assertIsNone(load.severity_verdict(["DOUBT", "REJECT"], "REJECT"))

    def test_low_confidence_sure_becomes_doubt(self):
        sure = {"got": "SURE", "fail": "SURE indebido"}
        self.assertEqual({"got": "DOUBT", "fail": None}, load.with_sure_threshold(sure, {"SURE": 0.8}, ["DOUBT"], 0.9))
        self.assertEqual(sure, load.with_sure_threshold(sure, {"SURE": 0.95}, ["DOUBT"], 0.9))

    def test_missing_configuration_is_an_error(self):
        with self.assertRaises(ValueError):
            load.app_config("copilot:\n  gemini:\n    model-name: x\n")


if __name__ == "__main__":
    unittest.main()
