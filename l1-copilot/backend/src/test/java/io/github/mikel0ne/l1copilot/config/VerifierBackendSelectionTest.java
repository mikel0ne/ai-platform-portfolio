package io.github.mikel0ne.l1copilot.config;

import dev.langchain4j.model.chat.ChatModel;
import io.github.mikel0ne.l1copilot.agent.cloudflare.ClefTransport;
import io.github.mikel0ne.l1copilot.agent.llm.ClefVerifier;
import io.github.mikel0ne.l1copilot.agent.llm.RoutingVerifier;
import io.github.mikel0ne.l1copilot.agent.llm.Verifier;
import io.github.mikel0ne.l1copilot.agent.llm.VerifierProperties;
import io.github.mikel0ne.l1copilot.agent.llm.VerifierProperties.Backend;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class VerifierBackendSelectionTest {

    private final ChatModel gemini = mock(ChatModel.class);

    private static ClefTransport transport(boolean configured) {
        return new ClefTransport() {
            @Override
            public JsonNode decide(String model, String state, Map<String, Object> questions) {
                throw new AssertionError("no call expected");
            }

            @Override
            public boolean isConfigured() {
                return configured;
            }
        };
    }

    private Verifier select(Backend backend, boolean configured) {
        return AgentConfig.verifierFor(new VerifierProperties(backend, 0.9), gemini, transport(configured));
    }

    @Test
    @DisplayName("clef-2 with Cloudflare credentials verifies with Clef, read and action prompts alike")
    void clefWithCredentials() throws Exception {
        Verifier verifier = select(Backend.CLEF_2, true);

        assertThat(verifier).isInstanceOf(RoutingVerifier.class);
        assertThat(clefBranches(verifier)).isTrue();
    }

    @Test
    @DisplayName("gemini keeps the langchain4j verifier, credentials or not")
    void geminiKeepsTheLangchainVerifier() throws Exception {
        assertThat(clefBranches(select(Backend.GEMINI, true))).isFalse();
        assertThat(clefBranches(select(Backend.GEMINI, false))).isFalse();
    }

    @Test
    @DisplayName("clef-2 without Cloudflare credentials falls back to Gemini instead of failing every turn")
    void clefWithoutCredentialsFallsBack() throws Exception {
        assertThat(clefBranches(select(Backend.CLEF_2, false))).isFalse();
    }

    @Test
    @DisplayName("Without configuration the verifier is Gemini with a 0.9 threshold")
    void defaults() {
        VerifierProperties defaults = new Binder(new MapConfigurationPropertySource(Map.of()))
                .bindOrCreate("copilot.verifier", VerifierProperties.class);

        assertThat(defaults.backend()).isEqualTo(Backend.GEMINI);
        assertThat(defaults.sureThreshold()).isEqualTo(0.9);
    }

    @Test
    @DisplayName("application.yml ships the verifier on Gemini; clef-2 is a one-line change")
    void shippedYmlVerifiesWithGemini() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        VerifierProperties shipped = new Binder(new MapConfigurationPropertySource(yaml.getObject()))
                .bindOrCreate("copilot.verifier", VerifierProperties.class);

        assertThat(shipped.backend()).isEqualTo(Backend.GEMINI);
        assertThat(shipped.sureThreshold()).isEqualTo(0.9);
        assertThat(Backend.CLEF_2.model()).isEqualTo("clef-2");
    }

    @Test
    @DisplayName("A threshold outside [0, 1] is rejected at startup")
    void rejectsInvalidThreshold() {
        assertThatThrownBy(() -> new VerifierProperties(Backend.CLEF_2, 1.5)).isInstanceOf(IllegalArgumentException.class);
    }

    private static boolean clefBranches(Verifier verifier) throws Exception {
        var read = RoutingVerifier.class.getDeclaredField("read");
        var action = RoutingVerifier.class.getDeclaredField("action");
        read.setAccessible(true);
        action.setAccessible(true);
        return read.get(verifier) instanceof ClefVerifier && action.get(verifier) instanceof ClefVerifier;
    }
}
