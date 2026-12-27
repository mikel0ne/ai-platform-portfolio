package io.github.mikel0ne.l1copilot.config;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import io.github.mikel0ne.l1copilot.agent.cloudflare.DecisionTransportException;
import io.github.mikel0ne.l1copilot.agent.cloudflare.DecisionTransport;
import io.github.mikel0ne.l1copilot.agent.llm.DecisionVerifier;
import io.github.mikel0ne.l1copilot.agent.llm.FallbackVerifier;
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
import tools.jackson.databind.json.JsonMapper;

import io.github.mikel0ne.l1copilot.resilience.CircuitBreakerProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.mock;

class VerifierBackendSelectionTest {

    private final ChatModel gemini = mock(ChatModel.class);

    private static DecisionTransport transport(boolean configured) {
        return new DecisionTransport() {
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
        return AgentConfig.verifierFor(new VerifierProperties(backend, 0.9), gemini, transport(configured),
                new CircuitBreakerProperties(3, Duration.ofMinutes(5)));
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
    @DisplayName("Without configuration the verifier is clef-2 with a 0.9 threshold and the Gemini fallback on")
    void defaults() {
        VerifierProperties defaults = new Binder(new MapConfigurationPropertySource(Map.of()))
                .bindOrCreate("copilot.verifier", VerifierProperties.class);

        assertThat(defaults.backend()).isEqualTo(Backend.CLEF_2);
        assertThat(defaults.sureThreshold()).isEqualTo(0.9);
        assertThat(defaults.fallback().enabled()).isTrue();
    }

    @Test
    @DisplayName("application.yml ships the verifier on gemini-decision-2 with clef-2 behind it and the shared circuit breaker")
    void shippedYmlVerifiesWithGeminiDecision() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        VerifierProperties shipped = new Binder(new MapConfigurationPropertySource(yaml.getObject()))
                .bindOrCreate("copilot.verifier", VerifierProperties.class);

        CircuitBreakerProperties breaker = new Binder(new MapConfigurationPropertySource(yaml.getObject()))
                .bindOrCreate("copilot.resilience.circuit-breaker", CircuitBreakerProperties.class);

        assertThat(shipped.backend()).isEqualTo(Backend.GEMINI_DECISION_2);
        assertThat(shipped.sureThreshold()).isEqualTo(0.9);
        assertThat(shipped.fallback().enabled()).isTrue();
        assertThat(shipped.fallback().backend()).isEqualTo(VerifierProperties.FallbackBackend.CLEF_2);
        assertThat(Backend.GEMINI_DECISION_2.model()).isEqualTo("gemini-decision-2");
        assertThat(Backend.CLEF_2.model()).isEqualTo("clef-2");
        assertThat(breaker.failureThreshold()).isEqualTo(3);
        assertThat(breaker.openDuration()).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    @DisplayName("A threshold outside [0, 1] is rejected at startup")
    void rejectsInvalidThreshold() {
        assertThatThrownBy(() -> new VerifierProperties(Backend.CLEF_2, 1.5)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("clef-2 with the fallback wraps both branches in a FallbackVerifier; without it they are bare Clef")
    void fallbackWrapsTheClefBranches() throws Exception {
        assertThat(branch(select(Backend.CLEF_2, true), "read")).isInstanceOf(FallbackVerifier.class);
        assertThat(branch(select(Backend.CLEF_2, true), "action")).isInstanceOf(FallbackVerifier.class);

        Verifier noFallback = AgentConfig.verifierFor(
                new VerifierProperties(Backend.CLEF_2, 0.9, new VerifierProperties.Fallback(false)), gemini,
                transport(true), new CircuitBreakerProperties(3, Duration.ofMinutes(5)));

        assertThat(branch(noFallback, "read")).isInstanceOf(DecisionVerifier.class);
    }

    @Test
    @DisplayName("When Clef fails the verifier asks the configured fallback model, never the router's one")
    void fallbackUsesItsOwnModel() {
        ChatModel router = mock(ChatModel.class);
        ChatModel fallbackModel = mock(ChatModel.class);
        DecisionTransport failing = new DecisionTransport() {
            @Override
            public JsonNode decide(String model, String state, Map<String, Object> questions) {
                throw new DecisionTransportException("HTTP 503");
            }

            @Override
            public boolean isConfigured() {
                return true;
            }
        };
        Verifier verifier = AgentConfig.verifierFor(new VerifierProperties(Backend.CLEF_2, 0.9), router, fallbackModel,
                failing, new CircuitBreakerProperties(3, Duration.ofMinutes(5)));

        try {
            verifier.verify("cancela el pedido", "CANCEL", "#1");
        } catch (RuntimeException expected) {
            // the mocked model returns nothing; only who was asked matters
        }

        verify(fallbackModel).chat(any(ChatRequest.class));
        verify(router, never()).chat(any(ChatRequest.class));
    }

    @Test
    @DisplayName("gemini-decision-2 asks the decision model and, when it fails, Clef with the same threshold")
    void geminiDecisionFallsBackToClef() {
        List<String> asked = new ArrayList<>();
        DecisionTransport clef = answering(asked, "{\"answers\":{\"verdict\":{\"choice\":\"SURE\",\"probabilities\":{\"SURE\":0.95}}}}");
        DecisionTransport decisions = answering(asked, null);
        VerifierProperties properties = new VerifierProperties(Backend.GEMINI_DECISION_2, 0.9,
                new VerifierProperties.Fallback(true, VerifierProperties.FallbackBackend.CLEF_2, "gemini-3.1-flash-lite"));
        Verifier verifier = AgentConfig.verifierFor(properties, gemini, gemini, clef,
                new CircuitBreakerProperties(3, Duration.ofMinutes(5)), decisions);

        assertThat(verifier.verify("cancela el pedido", "CANCEL", "#1").verdict()).isEqualTo("SURE");
        assertThat(asked).containsExactly("gemini-decision-2", "clef-2");
        verify(gemini, never()).chat(any(ChatRequest.class));
    }

    private static DecisionTransport answering(List<String> asked, String answer) {
        return (model, state, questions) -> {
            asked.add(model);
            if (answer == null) {
                throw new DecisionTransportException("HTTP 429");
            }
            return JsonMapper.shared().readTree(answer);
        };
    }

    private static boolean clefBranches(Verifier verifier) throws Exception {
        return isClef(branch(verifier, "read")) && isClef(branch(verifier, "action"));
    }

    private static boolean isClef(Object branch) throws Exception {
        if (branch instanceof FallbackVerifier) {
            var primary = FallbackVerifier.class.getDeclaredField("primary");
            primary.setAccessible(true);
            return primary.get(branch) instanceof DecisionVerifier;
        }
        return branch instanceof DecisionVerifier;
    }

    private static Object branch(Verifier verifier, String name) throws Exception {
        var field = RoutingVerifier.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(verifier);
    }
}
