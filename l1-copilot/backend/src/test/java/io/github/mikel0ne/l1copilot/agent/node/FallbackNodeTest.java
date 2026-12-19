package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.SupportState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class FallbackNodeTest {

    private final FallbackNode node = new FallbackNode();

    private String toolResult(int attempts) {
        Map<String, Object> data = new HashMap<>(SupportState.TURN_RESETS);
        data.put(SupportState.CLARIFY_ATTEMPTS, attempts);
        return (String) node.apply(new SupportState(data)).get(SupportState.TOOL_RESULT);
    }

    @Test
    @DisplayName("first miss states the supported capabilities as facts")
    void firstMissListsCapabilities() {
        assertThat(toolResult(0)).startsWith("Hecho:").contains("capacidades").contains("dudas generales");
    }

    @Test
    @DisplayName("repeated misses describe the unclear message and never give orders to the responder")
    void clarifyTextsAreFacts() {
        assertThat(toolResult(1)).startsWith("Hecho:").contains("poco claro").contains("PEDIDO_EN_FOCO");
        assertThat(toolResult(2)).startsWith("Hecho:").contains("poco claro").contains("menú principal");
    }
}
