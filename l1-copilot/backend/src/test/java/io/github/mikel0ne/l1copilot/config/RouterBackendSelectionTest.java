package io.github.mikel0ne.l1copilot.config;

import dev.langchain4j.model.chat.ChatModel;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier;
import io.github.mikel0ne.l1copilot.agent.router.ClefIntentClassifier;
import io.github.mikel0ne.l1copilot.agent.router.RouterProperties;
import io.github.mikel0ne.l1copilot.agent.router.RouterProperties.Backend;
import io.github.mikel0ne.l1copilot.agent.router.RouterProperties.Cloudflare;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class RouterBackendSelectionTest {

    private static final Cloudflare NO_CREDENTIALS = new Cloudflare(null, null);
    private static final Cloudflare CREDENTIALS = new Cloudflare("account", "token");

    private final ChatModel gemini = mock(ChatModel.class);

    private IntentClassifier select(Backend backend, Cloudflare cloudflare) {
        return AgentConfig.routerFor(new RouterProperties(backend, cloudflare), gemini, RestClient::builder);
    }

    @Test
    @DisplayName("clef-2 with Cloudflare credentials routes with Clef")
    void clefWithCredentials() {
        assertThat(select(Backend.CLEF_2, CREDENTIALS)).isInstanceOf(ClefIntentClassifier.class);
    }

    @Test
    @DisplayName("gemini keeps the langchain4j router, credentials or not")
    void geminiKeepsTheLangchainRouter() {
        assertThat(select(Backend.GEMINI, CREDENTIALS)).isNotInstanceOf(ClefIntentClassifier.class);
        assertThat(select(Backend.GEMINI, NO_CREDENTIALS)).isNotInstanceOf(ClefIntentClassifier.class);
    }

    @Test
    @DisplayName("clef-2 without Cloudflare credentials falls back to Gemini instead of failing every turn")
    void clefWithoutCredentialsFallsBack() {
        assertThat(select(Backend.CLEF_2, NO_CREDENTIALS)).isNotInstanceOf(ClefIntentClassifier.class);
    }

    @Test
    @DisplayName("The yml value clef-2 names the Cloudflare model clef-2")
    void backendNamesTheModel() {
        assertThat(Backend.CLEF_2.model()).isEqualTo("clef-2");
    }
}
