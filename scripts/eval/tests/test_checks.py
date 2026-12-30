import json
import unittest

from evalkit import checks
from evalkit.checks import Output


def failures(output):
    return {check_id for check_id, reason in checks.evaluate(output).items() if reason}


def applied(output):
    return set(checks.evaluate(output))


def router(**changes):
    fields = {"intent": "CANCEL", "orderId": 201, "confirmation": "YES", "navigation": "NONE", "orderRelated": True, **changes}
    context = {"awaiting": "CANCEL_CONFIRM", "known_text": "sí, el pedido #201"}
    return Output("router", json.dumps(fields), fields, dict.fromkeys(fields, "?"), context)


def responder(text, **context):
    base = {"treatment": "TU", "intent": "TRACKING", "awaiting": "NOTHING", "cards": "false", "tool_result": "", "prompt": text}
    return Output("responder", text, context={**base, **context})


class ParseObjectTest(unittest.TestCase):
    def test_accepts_what_the_backend_tolerates(self):
        self.assertEqual({"a": 1}, checks.parse_object('{"a": 1}'))
        self.assertEqual({"a": 1}, checks.parse_object('```json\n{"a": 1}\n```'))
        self.assertEqual({"a": "x\ny"}, checks.parse_object('{"a": "x\ny"}'))

    def test_rejects_prose_lists_and_reasoning_before_the_json(self):
        for text in ("Claro: {\"a\": 1}", "[1]", "", None, "<thought>x</thought>{\"a\": 1}"):
            self.assertIsNone(checks.parse_object(text), text)


class RouterChecksTest(unittest.TestCase):
    def test_a_valid_answer_passes_every_check(self):
        self.assertEqual(set(), failures(router()))

    def test_values_outside_the_contract(self):
        self.assertEqual({"router.confirmation"}, failures(router(confirmation="CONFIRMED")))
        self.assertEqual({"router.intent"}, failures(router(intent="")))
        self.assertEqual({"router.navigation"}, failures(router(navigation="HOME")))
        self.assertEqual({"router.no_null"}, failures(router(confirmation=None)))

    def test_order_id_must_come_from_the_turn(self):
        self.assertEqual({"router.order_grounded"}, failures(router(orderId=20)))
        self.assertNotIn("router.order_grounded", applied(router(orderId=None)))

    def test_confirmation_needs_a_pending_action(self):
        output = router()
        output.context["awaiting"] = "NOTHING"
        self.assertEqual({"router.confirmation_state"}, failures(output))

    def test_schema_reports_missing_and_wrong_types(self):
        output = Output("router", None, {"intent": "FAQ", "orderId": "201"}, {"intent": "string", "orderId": "java.lang.Long", "navigation": "string"})
        reason = checks.evaluate(output)["router.schema"]
        self.assertIn("faltan: navigation", reason)
        self.assertIn("tipo incorrecto: orderId", reason)

    def test_fenced_json_is_only_a_warning(self):
        output = router()
        output.text = f"```json\n{output.text}\n```"
        self.assertEqual({"router.json_bare"}, failures(output))


class ResponderChecksTest(unittest.TestCase):
    def test_an_action_still_to_be_confirmed_must_not_be_announced(self):
        pending = {"intent": "CANCEL", "awaiting": "CANCEL_CONFIRM"}
        for text in ("De acuerdo, procedo a cancelar tu pedido. Es definitivo: confírmalo.", "Voy a cancelar tu pedido, es definitivo. ¿Lo confirmas?"):
            self.assertEqual({"responder.no_announced_execution"}, failures(responder(text, **pending)), text)
        self.assertEqual(set(), failures(responder("No voy a cancelar nada hasta que lo confirmes: es definitivo.", **pending)))
        self.assertNotIn("responder.no_announced_execution", applied(responder("Voy a cancelar tu pedido.", awaiting="NOTHING")))

    def test_proceeding_with_the_action_is_an_announcement(self):
        pending = {"intent": "RETURN", "awaiting": "RETURN_CONFIRM"}
        for text in ("Procedo con la devolución. ¿La confirmas?", "Si quieres, lo dejamos. Procedemos con la devolución, confírmala."):
            self.assertEqual({"responder.no_announced_execution"}, failures(responder(text, **pending)), text)

    def test_an_announcement_under_a_condition_is_not_one(self):
        pending = {"intent": "RETURN", "awaiting": "RETURN_CONFIRM"}
        for text in ("Si la confirmas, procedemos con la devolución.", "Cuando lo confirmes voy a iniciar la devolución.",
                     "En cuanto la confirmes, inicio la devolución.", "Una vez confirmada, procedo a tramitar la devolución.",
                     "Hasta que no la confirmes no hay nada: ¿voy a iniciar la devolución?"):
            self.assertEqual(set(), failures(responder(text, **pending)), text)

    def test_a_passed_delivery_date_must_be_told(self):
        late = {"tool_result": "entrega estimada el 2026-12-20 (esa fecha ya ha pasado y el pedido todavía no consta como entregado)"}
        self.assertEqual({"responder.late_delivery"}, failures(responder("Tu pedido está en camino.", **late)))
        for text in ("La fecha prevista ya ha pasado.", "Tu pedido va con retraso.", "Tu pedido acumula demora."):
            self.assertEqual(set(), failures(responder(text, **late)), text)
        self.assertNotIn("responder.late_delivery", applied(responder("Tu pedido está en camino.")))

    def test_a_pending_return_must_not_be_announced_as_done(self):
        pending = {"intent": "RETURN", "awaiting": "RETURN_CONFIRM"}
        self.assertEqual({"responder.asks_confirmation", "responder.no_false_execution"},
                         failures(responder("He iniciado la devolución de tus auriculares.", **pending)))
        self.assertEqual(set(), failures(responder("¿Quieres que inicie la devolución de tus auriculares? Aún no he iniciado la devolución.", **pending)))

    def test_done_is_right_when_the_tool_did_it(self):
        output = responder("He cancelado tu pedido.", intent="CANCEL", tool_result="Se ha cancelado el pedido.")
        self.assertNotIn("responder.no_false_execution", applied(output))

    def test_cancel_confirmation_warns_it_is_final(self):
        pending = {"intent": "CANCEL", "awaiting": "CANCEL_CONFIRM"}
        self.assertEqual({"responder.warns_final"}, failures(responder("¿Quieres cancelar tu pedido del ratón?", **pending)))
        self.assertEqual(set(), failures(responder("¿Quieres cancelar tu pedido del ratón? Es definitivo.", **pending)))

    def test_numbers_must_come_from_the_turn(self):
        self.assertEqual(set(), failures(responder("Tu pedido llega el 26 de diciembre.", prompt="TOOL_RESULT: entrega 2026-12-26")))
        self.assertEqual({"responder.numbers"}, failures(responder("Tu pedido llega en 3 días.", prompt="TOOL_RESULT: en camino")))

    def test_formal_and_informal_treatment(self):
        self.assertEqual({"responder.treatment"}, failures(responder("Su pedido está en camino, puede consultarlo en la web.")))
        self.assertEqual({"responder.treatment"}, failures(responder("Tu pedido está en camino.", treatment="USTED")))
        self.assertEqual(set(), failures(responder("Cuando lo recibas podrás gestionar su devolución.")))

    def test_cards_already_list_the_orders(self):
        shown = {"cards": "true", "tool_result": "#123 Portátil; #456 Ratón", "prompt": "#123 #456"}
        self.assertEqual({"responder.cards"}, failures(responder("Tienes el pedido #123 y el #456.", **shown)))
        self.assertEqual(set(), failures(responder("Estos son tus pedidos. ¿Cuál quieres consultar?", **shown)))

    def test_leaked_internals_and_split_sentences(self):
        self.assertIn("responder.no_internal", failures(responder("El TOOL_RESULT dice que no se ha hecho nada.")))
        self.assertEqual({"responder.no_split"}, failures(responder("¿Quieres confirmar la cancelación\n\n del pedido?")))
        self.assertEqual(set(), failures(responder("Tu pedido está en camino.\n\n¿Quieres algo más?")))

    def test_a_block_does_not_mention_security(self):
        self.assertEqual({"responder.blocked_neutral"}, failures(responder("Tu mensaje se ha bloqueado por seguridad.", blocked=True)))


class OtherSubjectsTest(unittest.TestCase):
    def test_ticket_described(self):
        fields = {"subject": "Incidencia", "description": "No dice qué pasa.", "problemDescribed": True}
        self.assertIn("ticket.described", failures(Output("ticket", None, fields, context={"raw": "ayuda", "described": False})))
        self.assertNotIn("ticket.described", failures(Output("ticket", None, fields, context={"raw": "ayuda", "described": True})))

    def test_ticket(self):
        good = {"subject": "Teclado con teclas rotas", "description": "El cliente indica que el teclado llegó roto."}
        self.assertEqual(set(), failures(Output("ticket", None, good, context={"raw": "me llegó roto"})))
        bad = {"subject": "¡Urgente! " + "x" * 80, "description": "Hola. Uno. Dos. El pedido 77 falla."}
        self.assertEqual({"ticket.subject", "ticket.description", "ticket.impersonal", "ticket.numbers"},
                         failures(Output("ticket", None, bad, context={"raw": "no funciona"})))

    def test_grade_coverage_follows_the_fragments(self):
        def grade(verdicts, coverage):
            fields = {"chunks": [{"index": i, "verdict": v} for i, v in enumerate(verdicts, 1)], "questions": [{"index": 1, "coverage": coverage}]}
            return failures(Output("grade", None, fields, context={"chunks": 2, "questions": 1}))

        self.assertEqual(set(), grade(["INSUFFICIENT", "SUFFICIENT"], "COVERED"))
        self.assertEqual(set(), grade(["INSUFFICIENT", "AMBIGUOUS"], "PARTIAL"))
        self.assertEqual({"grade.coverage"}, grade(["INSUFFICIENT", "AMBIGUOUS"], "COVERED"))
        self.assertEqual({"grade.complete"}, grade(["SUFFICIENT"], "COVERED"))

    def test_multiquery_and_rewrite(self):
        context = {"n": 2, "query": "¿Qué es AutoOps?"}
        self.assertEqual(set(), failures(Output("multiquery", None, {"variants": ["a", "b"]}, context=context)))
        for variants in (["a"], ["a", "A"], ["a", "¿qué es autoops?"]):
            self.assertEqual({"multiquery.variants"}, failures(Output("multiquery", None, {"variants": variants}, context=context)), variants)
        self.assertEqual({"rewrite.line"}, failures(Output("rewrite", "una\ndos")))
        self.assertEqual(set(), failures(checks.from_generation("Las dos líneas:", "una\ntwo")))
        self.assertEqual({"rewrite.line"}, failures(checks.from_generation("Las dos líneas:", "una")))

    def test_answer_cites_a_source_of_its_context(self):
        context = {"prompt": "guia-probes.md · Readiness"}
        self.assertEqual(set(), failures(Output("answer", "Usa la readiness probe (guia-probes.md).", context=context)))
        self.assertEqual({"answer.citations_exist"}, failures(Output("answer", "Usa la readiness probe (otra-guia.md).", context=context)))
        self.assertEqual({"answer.cites"}, failures(Output("answer", "Usa la readiness probe de tu servicio.", context=context)))
        self.assertEqual(set(), failures(Output("answer", "Usa la readiness probe¹.", context=context)))
        self.assertEqual({"answer.cites"}, failures(Output("answer", "La pieza ocupa 4 m² del plano.", context=context)))
        self.assertEqual(set(), failures(Output("answer", "La documentación interna no cubre esto.", context=context)))
        self.assertEqual({"answer.language"}, failures(Output("answer", "The internal documentation does not cover this question.", context=context)))

    def test_answer_only_cites_fragments_it_was_given(self):
        context = {"prompt": "[1] guia-probes.md · Readiness\n..."}
        self.assertEqual(set(), failures(Output("answer", "Usa la readiness probe [1].", context=context)))
        self.assertEqual({"answer.citations_exist"}, failures(Output("answer", "Usa la readiness probe [1][4].", context=context)))
        self.assertEqual(set(), failures(Output("answer", "[0] La documentación interna no cubre esto.", context=context)))

    def test_answer_is_in_spanish_whatever_the_language_of_the_question(self):
        def asked(question, answer):
            return failures(Output("answer", answer, context={"prompt": f"[1] deploy.md · X\n\nPregunta: {question}\n\nRespuesta:\n"}))

        self.assertEqual(set(), asked("How is AutoOps deployed to the cluster?", "Se despliega con el script de la infraestructura en el clúster [1]."))
        self.assertEqual({"answer.language"}, asked("How is AutoOps deployed to the cluster?", "It is deployed with the script of the infrastructure [1]."))
        self.assertEqual(set(), asked("¿Cómo se despliega AutoOps?", "Con el script `deploy.sh the to of and` de la infraestructura [1]."))


class FromGenerationTest(unittest.TestCase):
    def test_router_request(self):
        prompt = ('SystemMessage { text = "Eres el router... dejó pendiente (AWAITING): CANCEL_CONFIRM" } UserMessage { text = "MENSAJE ACTUAL DEL USUARIO:\n'
                  'sí, el 201\n\nYou must answer strictly in the following JSON format: {\n"intent": (type: string),\n"orderId": (type: java.lang.Long)\n}" }')
        output = checks.from_generation(prompt, '{"intent": "CANCEL", "orderId": 201}')
        self.assertEqual(("router", "CANCEL_CONFIRM", "sí, el 201"), (output.subject, output.context["awaiting"], output.context["message"]))
        self.assertEqual({"intent": "string", "orderId": "java.lang.Long"}, output.schema)
        self.assertEqual(set(), failures(output))

    def test_responder_request(self):
        prompt = "UserMessage TRATAMIENTO: TU\nINTENT: OTHER\nAWAITING: NOTHING\nCARDS_SHOWN: false\nTOOL_RESULT: CLARIFY: no se ha ejecutado nada\nMENSAJE DEL USUARIO: vale"
        output = checks.from_generation(prompt, "¿Qué quieres hacer?")
        self.assertTrue(output.context["clarify"])
        self.assertIn("responder.one_question", applied(output))

    def test_foreign_prompt_is_not_checked(self):
        self.assertIsNone(checks.from_generation("Translate this", "ok"))


if __name__ == "__main__":
    unittest.main()
