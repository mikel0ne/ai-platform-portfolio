package io.github.mikel0ne.l1copilot.agent.cloudflare;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CloudflareClefTransportTest {

    private static final JsonMapper JSON = new JsonMapper();

    @Test
    @DisplayName("The body carries the model, the state and the typed questions")
    void bodyCarriesModelStateAndQuestions() {
        JsonNode body = JSON.valueToTree(CloudflareClefTransport.requestBody("clef-2", "STATE",
                Map.of("verdict", Map.of("type", "choice"))));

        assertThat(List.copyOf(body.propertyNames())).containsExactly("model", "state", "questions");
        assertThat(body.path("model").asString()).isEqualTo("clef-2");
        assertThat(body.path("state").asString()).isEqualTo("STATE");
        assertThat(body.path("questions").path("verdict").path("type").asString()).isEqualTo("choice");
    }

    @Test
    @DisplayName("Without credentials it is not configured, never asks for an HTTP client and refuses to call")
    void withoutCredentialsItIsInert() {
        CloudflareClefTransport transport = new CloudflareClefTransport(new CloudflareProperties(" ", null), () -> {
            throw new AssertionError("no HTTP client without credentials");
        });

        assertThat(transport.isConfigured()).isFalse();
        assertThatThrownBy(() -> transport.decide("clef-2", "s", Map.of()))
                .isInstanceOf(DecisionTransportException.class);
    }
}
