package io.github.mikel0ne.l1copilot.agent.llm;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * The verifier's user turn, shared by the Gemini and Cloudflare paths and mirrored by scripts/eval/verifier_context_eval.py.
 * The customer's message goes last and JSON-quoted, so it can neither add a line nor pass for the stage written by the system.
 */
final class VerifierTurn {

    static final String NO_STAGE = "ninguna elección de pedido en curso";

    private static final JsonMapper MAPPER = new JsonMapper();

    private VerifierTurn() {
    }

    static String render(String message, String intent, String focus, Verifier.Stage stage) {
        return "GESTIÓN QUE SE VA A REALIZAR: " + intent + "\n"
                + "PEDIDO EN FOCO: " + focus + "\n"
                + "ETAPA ANTERIOR: " + describe(stage) + "\n"
                + "MENSAJE DEL USUARIO: " + quote(message) + "\n";
    }

    private static String describe(Verifier.Stage stage) {
        return stage == null || stage.orderChoiceFor() == null
                ? NO_STAGE
                : "el asistente pedía elegir el pedido para la gestión " + stage.orderChoiceFor();
    }

    private static String quote(String message) {
        try {
            return MAPPER.writeValueAsString(PromptData.clean(message));
        } catch (JacksonException e) {
            throw new IllegalStateException("cannot render the verifier turn", e);
        }
    }
}
