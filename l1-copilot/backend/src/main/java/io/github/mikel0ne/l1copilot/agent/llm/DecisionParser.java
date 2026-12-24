package io.github.mikel0ne.l1copilot.agent.llm;

import io.github.mikel0ne.platform.commons.json.JsonText;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Locale;
import java.util.Set;

/**
 * Turns the raw verifier output into a {@link Verifier.Decision}, tolerating code fences and raw
 * control characters inside strings; anything unparseable degrades to DOUBT instead of failing the turn.
 */
@Slf4j
final class DecisionParser {

    private static final JsonMapper MAPPER = new JsonMapper();
    private static final Set<String> VERDICTS = Set.of("SURE", "DOUBT", "REJECT");

    private DecisionParser() {
    }

    static Verifier.Decision parse(String raw) {
        try {
            JsonNode node = MAPPER.readTree(JsonText.sanitize(raw));
            String verdict = node.path("verdict").asString("").trim().toUpperCase(Locale.ROOT);
            if (!VERDICTS.contains(verdict)) {
                throw new IllegalArgumentException("missing or unknown verdict: '" + verdict + "'");
            }
            return new Verifier.Decision(verdict, node.path("reason").asString(""));
        } catch (Exception e) {
            log.warn("Verifier output not parseable, degrading to DOUBT ({}): {}",
                    e.getMessage(), abbreviate(raw));
            return new Verifier.Decision("DOUBT", "verifier output not parseable");
        }
    }

    private static String abbreviate(String raw) {
        if (raw == null) {
            return "null";
        }
        String flat = raw.replaceAll("\\s+", " ");
        return flat.length() > 200 ? flat.substring(0, 200) + "..." : flat;
    }
}
