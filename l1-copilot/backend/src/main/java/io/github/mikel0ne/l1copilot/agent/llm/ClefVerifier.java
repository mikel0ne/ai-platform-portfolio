package io.github.mikel0ne.l1copilot.agent.llm;

import dev.langchain4j.exception.LangChain4jException;
import io.github.mikel0ne.l1copilot.agent.cloudflare.ClefTransport;
import io.github.mikel0ne.l1copilot.agent.cloudflare.ClefTransportException;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The verifier on a Cloudflare Workers AI decision model (Clef): the same prompt and the same verdict as the Gemini path, asked
 * as a typed "choice" question like scripts/eval/decision_eval.py. A SURE whose probability is under the threshold counts as DOUBT.
 */
public class ClefVerifier implements Verifier {

    /** A failed Clef call takes the same unavailable-model path as a failed Gemini verifier. */
    public static class ClefVerifierException extends LangChain4jException {

        public ClefVerifierException(String message) {
            super(message);
        }
    }

    static final String QUESTION = "verdict";
    static final String USER_TURN = "GESTIÓN QUE SE VA A REALIZAR: %s\nPEDIDO EN FOCO: %s\nMENSAJE DEL USUARIO: %s\n";
    static final Map<String, String> VERDICTS = verdicts();

    private static final Set<String> KNOWN = VERDICTS.keySet();

    private final ClefTransport transport;
    private final String model;
    private final String prompt;
    private final double sureThreshold;

    public ClefVerifier(ClefTransport transport, String model, String promptResource, double sureThreshold) {
        this.transport = transport;
        this.model = model;
        this.prompt = load(promptResource);
        this.sureThreshold = sureThreshold;
    }

    @Override
    public Decision verify(String message, String intent, String focus) {
        JsonNode result;
        try {
            result = transport.decide(model, USER_TURN.formatted(intent, focus, message), questions());
        } catch (ClefTransportException e) {
            throw new ClefVerifierException(e.getMessage());
        }
        return decide(result.path("answers").path(QUESTION), sureThreshold);
    }

    static Decision decide(JsonNode answer, double sureThreshold) {
        String choice = answer.path("choice").asString("").strip().toUpperCase(Locale.ROOT);
        if (!KNOWN.contains(choice)) {
            throw new ClefVerifierException("Cloudflare answer without a known verdict");
        }
        JsonNode probabilities = answer.path("probabilities");
        String scores = scores(probabilities);
        if ("SURE".equals(choice) && !(probabilities.path("SURE").asDouble(0) >= sureThreshold)) {
            return new Decision("DOUBT", "SURE under the threshold " + sureThreshold + " (" + scores + ")");
        }
        return new Decision(choice, scores);
    }

    private Map<String, Object> questions() {
        Map<String, Object> question = new LinkedHashMap<>();
        question.put("type", "choice");
        question.put("instructions", prompt);
        question.put("criteria", VERDICTS);
        return Map.of(QUESTION, question);
    }

    private static String scores(JsonNode probabilities) {
        StringBuilder out = new StringBuilder();
        for (String verdict : KNOWN) {
            JsonNode p = probabilities.path(verdict);
            out.append(out.isEmpty() ? "" : " ").append("p(").append(verdict).append(")=")
                    .append(p.isNumber() ? String.format(Locale.ROOT, "%.3f", p.doubleValue()) : "n/a");
        }
        return out.toString();
    }

    private static String load(String resource) {
        try (InputStream in = ClefVerifier.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("Verifier prompt not found: " + resource);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Map<String, String> verdicts() {
        Map<String, String> verdicts = new LinkedHashMap<>();
        verdicts.put("SURE", "claramente es eso, sin ambigüedad");
        verdicts.put("DOUBT", "plausible pero ambiguo: podría ser otra cosa (pregunta general, comentario, queja sin petición "
                + "concreta, duda sobre la propia conversación)");
        verdicts.put("REJECT", "claramente NO es eso: el mensaje no encaja con la gestión");
        return java.util.Collections.unmodifiableMap(verdicts);
    }
}
