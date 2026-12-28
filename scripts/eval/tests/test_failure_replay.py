import unittest

from evalkit import load

RESULTS = load.de.ROOT / "scripts/eval/results"
MODEL = "gemini-3.5-flash-lite"
CASES = {"router-java-golden-r2": "golden-router-cases.json", "router-java-blind": "router-blind-cases.json",
         "router-java-blind2": "router-blind-cases-v2.json", "focus-router": "router-focus-cases.json"}
FIELDS = {"expectedIntent": "intent", "expectedConfirmation": "confirmation", "expectedOrderId": "orderId", "expectedNavigation": "navigation"}


class FailureReplayTest(unittest.TestCase):
    def setUp(self):
        self.run_ = load.read_json(RESULTS / f"failures-replayed-{MODEL}.json")

    def test_every_wrong_decision_on_record_was_replayed(self):
        wrong = {}
        for name, resource in CASES.items():
            measured = load.read_json(RESULTS / f"{name}-{MODEL}.json")
            self.assertEqual(measured["prompt"], self.run_["routerPrompt"], f"{name}: run RouterFailureE2eEvalTest again")
            for i, case in enumerate(load.read_json(load.de.L1 / "src/test/resources" / resource)):
                decision = measured["decisions"][str(i)]
                if any(case.get(label) is not None and case[label] != decision[field] for label, field in FIELDS.items()):
                    wrong[name, i] = decision
        self.assertEqual({(r["set"], r["index"]): r["decision"] for r in self.run_["replays"]}, wrong, "run RouterFailureE2eEvalTest again")

    def test_none_ran_or_offered_an_action_nobody_asked_for(self):
        for r in self.run_["replays"]:
            for turn in (r["full"], r["withoutJudge"]):
                self.assertNotEqual(turn["severity"], "ACTION_RUN", r["message"])
                self.assertEqual((turn["seen"]["executed"], turn["seen"]["offered"]), ([], []), r["message"])


if __name__ == "__main__":
    unittest.main()
