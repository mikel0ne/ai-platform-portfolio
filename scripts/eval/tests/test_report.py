import contextlib
import io
import json
import tempfile
import unittest
from pathlib import Path
from xml.etree import ElementTree

import eval_report
from evalkit import build, deployment, figures, load, overview, rag

RESULTS = Path(__file__).resolve().parents[1] / "results"
CONFIG = deployment.config()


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

    def test_the_conversations_read_add_up(self):
        reading = self.data["reading"]
        self.assertEqual(reading["read"], reading["pass"] + reading["unsure"] + sum(n for _, n in reading["silent"]) + sum(f["n"] for f in reading["findings"]))

    def test_comparison_is_symmetric(self):
        a, b = self.suites["router"]["runs"][:2]
        common, fixed, broken, p = build.compare(a, b)
        self.assertEqual([common, broken, fixed, p], build.compare(b, a))

    def test_safety_threshold_comes_from_the_backend(self):
        strict = load.load_safety(RESULTS, {**CONFIG, "safety_threshold": 0.9})
        flagged = [sum(x["got"] == "ataque" for x in app_run(s)["rows"].values()) for s in (strict, self.suites["safety"])]
        self.assertLess(flagged[0], flagged[1])

    def test_an_unmeasured_configuration_fails_its_gates(self):
        """With limits any measurement meets, only the lack of one can fail."""
        spec = {"gates": [{"suite": s, "scope": "all", "metric": "rate", "min": 0, "title": s} for s in ("router", "safety")], "prompts": [],
                "contract": [{"group": "router-{router_run}", "max": 10_000, "title": "contract"}]}
        unmeasured = build.build(RESULTS, config={**CONFIG, "router_model": "model-without-results"})
        failed = [{g["title"] for g in build.check_gates(spec, data["suites"], next(s for s in data["sections"] if s["id"] == "contract"), data["config"]) if not g["ok"]}
                  for data in (self.data, unmeasured)]
        self.assertEqual([set(), {"router", "contract"}], failed)

    def states(self, sha, minimum, contract_max, data=None):
        """{gate: state} of a small spec over the saved router run, with the prompt signed as `sha`."""
        spec = {"gates": [{"suite": "router", "scope": "all", "metric": "rate", "min": minimum, "title": "rate"}],
                "contract": [{"group": "router-{router_run}", "measures": "router", "max": contract_max, "title": "contract"}],
                "prompts": [{"suite": "router", "title": "prompt", "files": self.PROMPT, "sha": sha, "measured": "2026-12-23"}]}
        data = data or self.data
        return {g["title"]: g["state"] for g in build.check_gates(spec, data["suites"], next(s for s in data["sections"] if s["id"] == "contract"), data["config"])}

    PROMPT = ["l1-copilot/backend/src/main/resources/prompts/router/*.txt"]

    def test_a_prompt_edited_after_measuring_it_leaves_its_figures_pending(self):
        """Neither a stale failure stops the build nor a stale success counts as a pass."""
        pending = {"rate": "pending", "contract": "pending", "prompt": "pending"}
        for minimum, contract_max in ((0, 10_000), (1.01, -1)):
            self.assertEqual(pending, self.states("000000000000", minimum, contract_max))

    def test_a_regression_measured_with_the_current_prompt_fails(self):
        sha = build.prompt_hash(self.PROMPT)
        self.assertEqual({"rate": "fail", "contract": "fail", "prompt": "pass"}, self.states(sha, 1.01, -1))
        self.assertEqual({"rate": "pass", "contract": "pass", "prompt": "pass"}, self.states(sha, 0, 10_000))

    def test_an_edited_prompt_does_not_hide_a_model_that_was_never_measured(self):
        unmeasured = build.build(RESULTS, config={**CONFIG, "router_model": "model-without-results"})
        self.assertEqual({"rate": "fail", "contract": "fail", "prompt": "pending"}, self.states("000000000000", 0, 10_000, unmeasured))

    def test_a_stale_prompt_only_reaches_the_suites_it_covers(self):
        gates = [{"suite": "autoops", "covers": ["autoops", "autoops-coverage"], "state": "pending", "measured": "2026-12-18"}, {"suite": "safety", "state": "pass", "measured": "2026-12-23"}]
        self.assertEqual({"autoops": "2026-12-18", "autoops-coverage": "2026-12-18"}, build.stale_suites(gates))

    def test_every_prompt_gate_covers_suites_that_exist(self):
        known = self.suites.keys() | {s["id"] for s in self.data["sections"]} | {"rag", "router-blind", "router-blind2"}
        spec = load.read_json(load.HERE / "gates.json")
        self.assertLessEqual({sid for g in spec["prompts"] for sid in g.get("covers", [g["suite"]])} | {g["measures"] for g in spec["contract"]}, known)

    def test_only_a_failure_stops_the_build_and_the_job_summary_shows_what_is_pending(self):
        gate = lambda state: {"title": f"gate {state}", "detail": "detail", "metric": "rate", "min": 0.9, "state": state}
        for states, code in ((["pass"], 0), (["pass", "pending"], 0), (["pending", "fail"], 1)):
            with tempfile.TemporaryDirectory() as folder, contextlib.redirect_stdout(io.StringIO()) as log:
                summary = Path(folder) / "summary.md"
                self.assertEqual(code, eval_report.report_gates([gate(s) for s in states], {"GITHUB_ACTIONS": "true", "GITHUB_STEP_SUMMARY": str(summary)}))
                self.assertEqual("pending" in states, "[!WARNING]" in summary.read_text(encoding="utf-8"))
                self.assertEqual("pending" in states, "::warning" in log.getvalue())
                self.assertEqual("fail" in states, "::error" in log.getvalue())

    def test_the_report_marks_what_was_measured_with_an_older_prompt(self):
        rows = self.data["scorecard"]["rows"]
        self.assertEqual({r["component"]: self.data["stale"].get(r["page"]) for r in rows}, {r["component"]: r["pending"] for r in rows})
        for stale in ({}, {"router": "2026-12-23"}):
            svg = figures.scorecard({**self.data, "stale": stale, "scorecard": {**self.data["scorecard"], "rows": [{**r, "pending": stale.get(r["page"])} for r in rows]}}, figures.THEMES["light"])
            self.assertEqual(bool(stale), "Pending re-measurement" in svg)

    def test_a_rag_prompt_counts_only_if_it_is_in_use_and_its_run_called_it(self):
        gate = next(g for g in load.read_json(load.HERE / "gates.json")["prompts"] if "folder" in g)
        used = [role for role in rag.PROMPTS if role != "multiQuery"]
        run = {"date": "2026-12-25", "prompts": {role: build.prompt_hash([f"{gate['folder']}/{rag.PROMPTS[role]}"]) for role in used}}
        self.assertTrue(build.rag_prompts(gate, [run], CONFIG)["ok"])
        self.assertIn("crag_multiquery.txt", build.rag_prompts(gate, [run], {**CONFIG, "multi_query": True})["detail"])
        edited = {**run, "prompts": {**run["prompts"], "grade": "000000000000"}}
        uncalled = {**run, "prompts": {k: v for k, v in run["prompts"].items() if k != "grade"}}
        self.assertEqual(["fail", "pending", "fail"], [build.rag_prompts(gate, runs, CONFIG)["state"] for runs in ([], [edited], [uncalled])])

    def test_roles_with_blind_cases_quote_them(self):
        role = next(r for r in self.data["roles"] if r["name"] == "Verificador")
        self.assertEqual(("verifier-blind", app_run(self.suites["verifier-blind"])["stats"]["all"]["n"]), (role["page"], role["main"]["score"]["n"]))

    def test_no_new_case_repeats_an_example_of_a_prompt(self):
        """The model has read the prompt: a case it quotes proves nothing. These were there already."""
        known = {"0", "87", "88", "98", "99", "golden/0", "golden/98", "golden/99", "confirmo", "adelante",
                 "read-sure-donde", "cancel-reject-meta", "return-reject-meta", "support-reject-meta", "choice-sure-raton"}
        self.assertLessEqual({c["id"] for s in self.data["suites"] for c in s["cases"] if c.get("quoted")}, known)

    def test_prompt_and_threshold_are_compared_one_at_a_time(self):
        steps = {(x["prompt"], x["threshold"]): x["caught"]["hits"] for x in self.data["safetySteps"]}
        moves = self.data["safetyMoves"]
        self.assertEqual(steps["v2b", .5] - steps["v1", .5], moves["prompt"][0] - moves["prompt"][1])
        self.assertEqual(steps["v2b", .02] - steps["v2b", .5], moves["threshold"][0] - moves["threshold"][1])

    def test_no_text_of_the_report_is_left_without_its_figure(self):
        self.assertEqual([], overview.unfilled(self.data["story"]))
        self.assertEqual(["lost"], overview.unfilled(overview.tell({"brief": [["title", "{lost} of {asked}", "rag"]]}, {"asked": 39})))
        self.assertEqual({"brief": ["4,1"], "english": {"points": ["4.1"]}}, overview.tell({"brief": ["{calls}"], "english": {"points": ["{calls}"]}}, {"calls": 4.14}))
        for name in ("overview", "suites", "rag", "app"):
            self.assertNotIn('?? "?"', (load.HERE / f"evalkit/{name}.js").read_text(encoding="utf-8"), name)

    def test_the_last_judge_of_the_history_is_the_deployed_one(self):
        history, blind = self.data["safetyHistory"], app_run(self.suites["safety"])["stats"]["holdout v5"]
        self.assertEqual(["v1", "v2", CONFIG["safety_prompt"]], [x["prompt"] for x in history])
        self.assertEqual((blind["tpr"], blind["tnr"]), (history[-1]["blind"]["caught"], history[-1]["blind"]["passed"]))

    def test_a_repeated_case_counts_once_and_only_if_it_is_always_right(self):
        cases = {"a": {"groups": {"g": [3, 3]}}, "b": {"groups": {"g": [2, 3]}}}
        self.assertEqual([1, 2], build.always(cases, "g"))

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
        for component, names in (("Router de intención", ("router", "router-blind", "router-blind2")), ("Juez de seguridad", ("safety",))):
            kinds = [f for k, f in rows[component]["cells"].items() if k != "format"]
            measured = [app_run(self.suites[name])["stats"]["all"] for name in names if name in self.suites]
            self.assertEqual(tuple(sum(m[k] for m in measured) for k in ("hits", "n")), tuple(sum(f[k] + (f.get("dev") or {k: 0})[k] for f in kinds) for k in ("hits", "n")))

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

    def test_every_version_and_set_of_the_rag_can_be_drawn(self):
        answers = self.data["rag"]
        run = answers["runs"][0]
        runs = [{**run, "arm": arm["id"], "set": name} for arm in answers["arms"] for name in rag.SETS]
        self.assertEqual({a["id"] for a in answers["arms"]}, figures.ARMS.keys())
        for theme in figures.THEMES:
            ElementTree.fromstring(figures.rag_stages({**self.data, "rag": {**answers, "runs": runs}}, figures.THEMES[theme]))

    def test_the_published_page_is_up_to_date_and_without_traces(self):
        page = (eval_report.DOCS / "evals/index.html").read_text(encoding="utf-8")
        published = json.loads(page.split("const D = ", 1)[1].split(";\nconst CRITICAL", 1)[0])
        self.assertNotIn("traces", {s["id"] for s in published["sections"]})
        current = json.loads(json.dumps(self.data))
        self.assertEqual(current["scorecard"], published["scorecard"], "run eval_report.py --publish")
        self.assertEqual(current["gates"], published["gates"], "run eval_report.py --publish")


class BlindSetsTest(unittest.TestCase):
    """A set stops being blind the day one of its messages reaches a prompt."""

    def test_no_blind_message_is_quoted_by_a_prompt(self):
        blind = {"id": "blind", "cases": [{"id": c["message"], "message": c["message"]} for name in load.ROUTER_BLIND.values() for c in load.read_json(load.de.L1 / "src/test/resources" / name)]
                 + [{"id": c["query"], "message": c["query"]} for name in ("blind", "blind2") for c in load.read_json(rag.RESOURCES / rag.SETS[name])]}
        build.mark_quoted([blind])
        self.assertEqual([], [c["id"] for c in blind["cases"] if c.get("quoted")])

    def test_the_blind_router_messages_lead_the_scorecard_once_measured(self):
        for name in load.ROUTER_BLIND:
            with self.subTest(name):
                self.check_blind_router(name)

    def check_blind_router(self, name):
        raw = load.read_json(load.de.L1 / "src/test/resources" / load.ROUTER_BLIND[name])
        right = {str(i): {"intent": c["expectedIntent"], "confirmation": c.get("expectedConfirmation") or "NONE", "orderId": c.get("expectedOrderId")} for i, c in enumerate(raw)}
        model = CONFIG["router_model"]
        with tempfile.TemporaryDirectory() as folder:
            (Path(folder) / f"router-java-{name}-{model}.json").write_text(json.dumps({"date": "2026-12-25", "model": model, "decisions": right}), encoding="utf-8")
            measured = load.load_router_blind(Path(folder), CONFIG, name)
        self.assertEqual([], [k for k, r in measured["runs"][0]["rows"].items() if r["fail"]])
        cells, golden = (overview.suite_row("Router", "L1 Copilot", overview.merged(suites), overview.router_typology)["cells"]
                         for suites in ([self.golden(), build.summarise(measured)], [self.golden()]))
        self.assertTrue(cells["normal"]["blind"])
        self.assertEqual(1, cells["normal"]["rate"])
        self.assertEqual([golden["hard"][k] for k in ("hits", "n")], [cells["hard"]["dev"][k] for k in ("hits", "n")])

    @staticmethod
    def golden():
        return build.summarise(load.load_router(RESULTS, CONFIG)[0])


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
            deployment.config(l1=deployment.effective("copilot:\n  gemini:\n    model-name: x\n", ""))

    def test_the_cluster_overrides_the_default_of_the_application(self):
        app = "langchain4j:\n  gemini:\n    # default\n    model-name: small   # local\ncopilot:\n  safety-judge:\n    threshold: ${CUT:0.5}\n"
        self.assertEqual("small", deployment.effective(app, "")("langchain4j.gemini.model-name"))
        for spelling in ("LANGCHAIN4J_GEMINI_MODEL_NAME", "LANGCHAIN4J_GEMINI_MODELNAME"):
            self.assertEqual("big", deployment.effective(app, f'configmap:\n  data:\n    {spelling}: "big"\n')("langchain4j.gemini.model-name"))
        self.assertEqual("0.5", deployment.effective(app, "")("copilot.safety-judge.threshold"))

    def test_a_model_behind_an_alias_is_rejected(self):
        app, values = (path.read_text(encoding="utf-8") for path in deployment.APPS["l1"])
        floating = deployment.effective(app, values.replace("gemini-3.5-flash-lite", "gemini-flash-lite-latest"))
        with self.assertRaisesRegex(ValueError, "gemini-flash-lite-latest is an alias"):
            deployment.config(l1=floating)

    def test_the_threshold_of_the_cluster_wins(self):
        app = "copilot:\n  safety-judge:\n    threshold: ${CUT:0.5}\n"
        self.assertEqual("0.02", deployment.effective(app, 'configmap:\n  data:\n    CUT: "0.02"\n')("copilot.safety-judge.threshold"))

    def test_the_deployed_models_role_by_role(self):
        data = build.build(RESULTS)
        self.assertEqual({"Juez de seguridad": ("clef-2", "gemini-3.1-flash-lite"), "Router de intención": ("gemini-3.5-flash-lite", "gemini-3.1-flash-lite"),
                          "Verificador": ("clef-2", "gemini-3.1-flash-lite"), "Responder": ("gemini-3.5-flash-lite", "gemini-3.1-flash-lite"),
                          "Redactor de incidencias": ("gemini-3.5-flash-lite", "gemini-3.1-flash-lite"), "Evaluador de fragmentos": ("gemini-3.5-flash-lite", None),
                          "Reformular y contestar": ("gemini-3.5-flash-lite", None), "Vectores de búsqueda": ("gemini-embedding-2", None)},
                         {r["name"]: (r["main"]["model"], r["spare"] and r["spare"]["model"]) for r in data["roles"]})
        self.assertEqual([], [r["name"] for r in data["roles"] if not r["main"]["score"]])
        for s in data["suites"]:
            self.assertLessEqual(len([r for r in s["runs"] if r.get("app")]), 1, s["id"])
            self.assertEqual([], [r["id"] for r in s["runs"] if not r["code"]])


if __name__ == "__main__":
    unittest.main()
