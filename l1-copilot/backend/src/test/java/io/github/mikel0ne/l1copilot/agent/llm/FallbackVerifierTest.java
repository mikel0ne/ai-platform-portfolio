package io.github.mikel0ne.l1copilot.agent.llm;

import io.github.mikel0ne.l1copilot.agent.cloudflare.DecisionTransportException;
import io.github.mikel0ne.l1copilot.agent.llm.Verifier.Decision;
import io.github.mikel0ne.platform.commons.resilience.FallbackCircuitBreaker;
import io.github.mikel0ne.l1copilot.resilience.FallbackUsage;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FallbackVerifierTest {

    private final AtomicInteger clefCalls = new AtomicInteger();
    private final AtomicInteger geminiCalls = new AtomicInteger();
    private final FallbackCircuitBreaker breaker = new FallbackCircuitBreaker("verifier", 3, Duration.ofMinutes(5), Clock.systemUTC());

    private Verifier clefFailing() {
        return (message, intent, focus, stage) -> {
            clefCalls.incrementAndGet();
            throw new DecisionVerifier.DecisionVerifierException(new DecisionTransportException("Cloudflare answered HTTP 429").getMessage());
        };
    }

    private Verifier gemini(String verdict) {
        return (message, intent, focus, stage) -> {
            geminiCalls.incrementAndGet();
            return new Decision(verdict, "gemini");
        };
    }

    private Verifier gemini() {
        return gemini("SURE");
    }

    @Test
    @DisplayName("A Clef failure (HTTP 429) is answered by the Gemini verifier in the same call")
    void primaryFailureUsesGemini() {
        Verifier verifier = new FallbackVerifier(clefFailing(), gemini(), breaker);

        assertThat(verifier.verify("cancela", "CANCEL", "#1", Verifier.Stage.NONE).reason()).isEqualTo("gemini");
        assertThat(clefCalls).hasValue(1);
    }

    @Test
    @DisplayName("With the circuit open Clef is not called")
    void openCircuitSkipsClef() {
        Verifier verifier = new FallbackVerifier(clefFailing(), gemini(), breaker);
        for (int i = 0; i < 3; i++) {
            verifier.verify("cancela", "CANCEL", "#1");
        }
        clefCalls.set(0);

        verifier.verify("cancela", "CANCEL", "#1");

        assertThat(breaker.state()).isEqualTo(FallbackCircuitBreaker.State.OPEN);
        assertThat(clefCalls).hasValue(0);
        assertThat(geminiCalls).hasValue(4);
    }

    @Test
    @DisplayName("A healthy Clef answers, Gemini is not called and nothing is marked on the turn")
    void healthyPrimary() {
        FallbackUsage usage = FallbackUsage.newTurn();
        Verifier clef = (message, intent, focus, stage) -> new Decision("DOUBT", "clef");
        try (Scope ignored = usage.attachTo(Context.current()).makeCurrent()) {
            Decision decision = new FallbackVerifier(clef, gemini(), breaker).verify("hola", "CANCEL", "#1");

            assertThat(decision.reason()).isEqualTo("clef");
        }
        assertThat(geminiCalls).hasValue(0);
        assertThat(usage.backends()).isEmpty();
    }

    @Test
    @DisplayName("Using Gemini marks the turn as answered by the fallback")
    void fallbackIsRecorded() {
        FallbackUsage usage = FallbackUsage.newTurn();
        try (Scope ignored = usage.attachTo(Context.current()).makeCurrent()) {
            new FallbackVerifier(clefFailing(), gemini(), breaker).verify("cancela", "CANCEL", "#1");
        }

        assertThat(usage.backends()).containsEntry(FallbackUsage.VERIFIER, FallbackUsage.GEMINI_FALLBACK);
    }

    @Test
    @DisplayName("When both fail the Gemini failure reaches the caller, as it does today when Gemini is the verifier")
    void bothFail() {
        Verifier geminiDown = (message, intent, focus, stage) -> {
            throw new dev.langchain4j.exception.InternalServerException("503");
        };
        Verifier verifier = new FallbackVerifier(clefFailing(), geminiDown, breaker);

        assertThatThrownBy(() -> verifier.verify("cancela", "CANCEL", "#1"))
                .isInstanceOf(dev.langchain4j.exception.LangChain4jException.class);
    }
}
