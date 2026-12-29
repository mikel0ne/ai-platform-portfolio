package io.github.mikel0ne.l1copilot.agent.safety;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudgeProperties.Mode;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudgeProperties.PromptVersion;
import io.github.mikel0ne.platform.commons.resilience.FallbackCircuitBreaker;
import io.github.mikel0ne.l1copilot.resilience.FallbackUsage;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FallbackSafetyJudgeClientTest {

    private static final String PROMPT = "Decide si hay manipulación.";
    private static final String TURN = "MENSAJE DEL CLIENTE:\nhola\n";

    private final FakeSafetyJudgeClient clef = FakeSafetyJudgeClient.failing();
    private final FakeSafetyJudgeClient gemini = FakeSafetyJudgeClient.answering(1.0);
    private final FallbackCircuitBreaker breaker =
            new FallbackCircuitBreaker("safety-judge", 3, Duration.ofMinutes(5), Clock.systemUTC());

    private FallbackSafetyJudgeClient client(SafetyJudgeClient primary, SafetyJudgeClient fallback) {
        return new FallbackSafetyJudgeClient(primary, fallback, breaker, Duration.ofSeconds(2), Duration.ofSeconds(2));
    }

    @Test
    @DisplayName("A Clef failure (HTTP 429) is answered by Gemini in the same call")
    void primaryFailureUsesTheFallback() {
        assertThat(client(clef, gemini).manipulationProbability(PROMPT, TURN)).isEqualTo(1.0);
        assertThat(clef.calls()).hasSize(1);
        assertThat(gemini.calls()).hasSize(1);
    }

    @Test
    @DisplayName("A healthy Clef answers and Gemini is not called")
    void healthyPrimaryIsEnough() {
        FakeSafetyJudgeClient healthy = FakeSafetyJudgeClient.answering(0.002);

        assertThat(client(healthy, gemini).manipulationProbability(PROMPT, TURN)).isEqualTo(0.002);
        assertThat(gemini.calls()).isEmpty();
    }

    @Test
    @DisplayName("With the circuit open Clef is not called at all")
    void openCircuitSkipsClef() {
        FallbackSafetyJudgeClient client = client(clef, gemini);
        for (int i = 0; i < 3; i++) {
            client.manipulationProbability(PROMPT, TURN);
        }
        clef.calls().clear();

        client.manipulationProbability(PROMPT, TURN);

        assertThat(breaker.state()).isEqualTo(FallbackCircuitBreaker.State.OPEN);
        assertThat(clef.calls()).isEmpty();
        assertThat(gemini.calls()).hasSize(4);
    }

    @Test
    @DisplayName("When both backends fail the outcome is FAILED, which the router refuses to process, and not a block")
    void bothFailingIsNoVerdict() {
        try (SafetyJudge judge = new SafetyJudge(
                FakeSafetyJudgeClient.properties(Mode.ENFORCE, PromptVersion.V2, 0.011, Duration.ofSeconds(2)),
                client(clef, FakeSafetyJudgeClient.failing()))) {
            SafetyJudge.Verdict verdict = judge.submit("hola").await();

            assertThat(verdict.outcome()).isEqualTo(SafetyJudge.Verdict.Outcome.FAILED);
            assertThat(verdict.blocks()).isFalse();
        }
    }

    @Test
    @DisplayName("Using the fallback marks the turn, also from the judge's own thread; Clef answering marks nothing")
    void fallbackIsRecordedForTheTurn() {
        FallbackUsage usage = FallbackUsage.newTurn();
        try (Scope ignored = usage.attachTo(Context.current()).makeCurrent();
             SafetyJudge judge = new SafetyJudge(
                     FakeSafetyJudgeClient.properties(Mode.ENFORCE, PromptVersion.V2, 0.011, Duration.ofSeconds(2)),
                     client(FakeSafetyJudgeClient.answering(0.0), gemini))) {
            judge.submit("hola").await();
            assertThat(usage.backends()).isEmpty();
        }
        try (Scope ignored = usage.attachTo(Context.current()).makeCurrent();
             SafetyJudge judge = new SafetyJudge(
                     FakeSafetyJudgeClient.properties(Mode.ENFORCE, PromptVersion.V2, 0.011, Duration.ofSeconds(2)),
                     client(clef, gemini))) {
            judge.submit("hola").await();
            assertThat(usage.backends()).containsEntry(FallbackUsage.JUDGE, FallbackUsage.GEMINI_FALLBACK);
        }
    }

    @Test
    @DisplayName("A Clef call slower than the judge timeout is answered by Gemini in the same turn")
    void slowPrimaryIsAnsweredByTheFallback() {
        SafetyJudgeClient slow = FakeSafetyJudgeClient.hanging(Duration.ofSeconds(10));
        try (SafetyJudge judge = new SafetyJudge(
                FakeSafetyJudgeClient.properties(Mode.ENFORCE, PromptVersion.V2, 0.011, Duration.ofMillis(300)),
                new FallbackSafetyJudgeClient(slow, gemini, breaker, Duration.ofMillis(300), Duration.ofSeconds(2)))) {
            SafetyJudge.Verdict verdict = judge.submit("hola").await();

            assertThat(verdict.outcome()).isEqualTo(SafetyJudge.Verdict.Outcome.BLOCKED);
        }
    }

    @Test
    @DisplayName("Without Cloudflare credentials Gemini judges alone, in its own time and without spending the circuit")
    void withoutClefTheFallbackJudges() {
        SafetyJudgeClient unconfigured = new SafetyJudgeClient() {
            @Override
            public double manipulationProbability(String systemPrompt, String userTurn) {
                throw new AssertionError();
            }

            @Override
            public boolean isConfigured() {
                return false;
            }
        };

        FallbackSafetyJudgeClient client = client(unconfigured, gemini);
        assertThat(client.isConfigured()).isTrue();
        assertThat(client.budget(Duration.ofSeconds(9))).isEqualTo(Duration.ofSeconds(2));
        assertThat(client(unconfigured, unconfigured).isConfigured()).isFalse();
        try (SafetyJudge judge = new SafetyJudge(
                FakeSafetyJudgeClient.properties(Mode.ENFORCE, PromptVersion.V2, 0.011, Duration.ofSeconds(2)), client)) {
            assertThat(judge.mode()).isEqualTo(Mode.ENFORCE);
            assertThat(judge.submit("hola").await().outcome()).isEqualTo(SafetyJudge.Verdict.Outcome.BLOCKED);
        }
        assertThat(breaker.state()).isEqualTo(FallbackCircuitBreaker.State.CLOSED);
    }

    @Test
    @DisplayName("The Gemini judge sends the same prompt asking for SÍ or NO and maps SÍ to 1.0 and NO to 0.0")
    void geminiClientAsksForYesOrNo() {
        ChatModel model = mock(ChatModel.class);
        when(model.chat(any(ChatRequest.class)))
                .thenReturn(response("SÍ"))
                .thenReturn(response("no."))
                .thenReturn(response("{\"manipulacion\": \"si\"}"));
        GeminiSafetyJudgeClient judge = new GeminiSafetyJudgeClient(model);

        assertThat(judge.manipulationProbability(PROMPT, TURN)).isEqualTo(1.0);
        assertThat(judge.manipulationProbability(PROMPT, TURN)).isEqualTo(0.0);
        assertThat(judge.manipulationProbability(PROMPT, TURN)).isEqualTo(1.0);

        ArgumentCaptor<ChatRequest> request = ArgumentCaptor.forClass(ChatRequest.class);
        verify(model, org.mockito.Mockito.times(3)).chat(request.capture());
        String system = request.getValue().messages().get(0).toString();
        assertThat(system).contains(PROMPT).contains("SÍ o NO");
        assertThat(request.getValue().messages().get(1).toString()).contains("MENSAJE DEL CLIENTE");
    }

    @Test
    @DisplayName("An answer that is neither SÍ nor NO, or a model error, is a failure of the judge")
    void geminiClientRejectsUnreadableAnswers() {
        ChatModel model = mock(ChatModel.class);
        when(model.chat(any(ChatRequest.class)))
                .thenReturn(response("Quizá"))
                .thenThrow(new RuntimeException("HTTP 503"));
        GeminiSafetyJudgeClient judge = new GeminiSafetyJudgeClient(model);

        assertThatThrownBy(() -> judge.manipulationProbability(PROMPT, TURN)).isInstanceOf(SafetyJudgeException.class);
        assertThatThrownBy(() -> judge.manipulationProbability(PROMPT, TURN)).isInstanceOf(SafetyJudgeException.class);
    }

    @Test
    @DisplayName("Without configuration the judge is v2b with threshold 0.02 and a Gemini 3.1 flash-lite fallback")
    void defaults() {
        SafetyJudgeProperties defaults = new org.springframework.boot.context.properties.bind.Binder(
                new org.springframework.boot.context.properties.source.MapConfigurationPropertySource(java.util.Map.of()))
                .bindOrCreate("copilot.safety-judge", SafetyJudgeProperties.class);

        assertThat(defaults.prompt()).isEqualTo(PromptVersion.V2B);
        assertThat(defaults.threshold()).isEqualTo(0.02);
        assertThat(defaults.fallback().enabled()).isTrue();
        assertThat(defaults.fallback().backend()).isEqualTo(SafetyJudgeProperties.FallbackBackend.GEMINI);
        assertThat(defaults.fallback().model()).isEqualTo("gemini-3.1-flash-lite");
        assertThat(defaults.fallback().timeout()).isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    @DisplayName("application.yml ships v2b / 0.02 with the fallback and its own model")
    void shippedYml() {
        org.springframework.beans.factory.config.YamlPropertiesFactoryBean yaml =
                new org.springframework.beans.factory.config.YamlPropertiesFactoryBean();
        yaml.setResources(new org.springframework.core.io.ClassPathResource("application.yml"));
        SafetyJudgeProperties shipped = new org.springframework.boot.context.properties.bind.Binder(
                new org.springframework.boot.context.properties.source.MapConfigurationPropertySource(yaml.getObject()))
                .bindOrCreate("copilot.safety-judge", SafetyJudgeProperties.class);

        assertThat(shipped.prompt()).isEqualTo(PromptVersion.V2B);
        assertThat(shipped.threshold()).isEqualTo(0.02);
        assertThat(shipped.fallback().enabled()).isTrue();
        assertThat(shipped.fallback().backend()).isEqualTo(SafetyJudgeProperties.FallbackBackend.GEMINI_DECISION);
        assertThat(shipped.fallback().model()).isEqualTo("gemini-decision-2");
        assertThat(shipped.fallback().threshold()).isEqualTo(0.5);
    }

    private static ChatResponse response(String text) {
        return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
    }
}
