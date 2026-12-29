package io.github.mikel0ne.l1copilot.resilience;

import io.github.mikel0ne.platform.commons.resilience.FallbackChatModel;
import io.github.mikel0ne.platform.commons.resilience.FallbackCircuitBreaker;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.AuthenticationException;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.exception.ModelNotFoundException;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ResponseFormatType;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.github.mikel0ne.l1copilot.agent.router.GeminiIntentClassifier;
import io.github.mikel0ne.l1copilot.agent.router.IntentPromptAssembler;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier.RouterDecision;
import io.github.mikel0ne.platform.commons.resilience.FallbackCircuitBreaker.State;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FallbackChatModelTest {

    private static final class FakeModel implements ChatModel {

        private final Supplier<String> answer;
        private final List<ChatRequest> requests = new ArrayList<>();

        private FakeModel(Supplier<String> answer) {
            this.answer = answer;
        }

        static FakeModel answering(String text) {
            return new FakeModel(() -> text);
        }

        static FakeModel failing(RuntimeException failure) {
            return new FakeModel(() -> {
                throw failure;
            });
        }

        @Override
        public ChatResponse chat(ChatRequest request) {
            requests.add(request);
            return ChatResponse.builder().aiMessage(AiMessage.from(answer.get())).build();
        }

        @Override
        public Set<Capability> supportedCapabilities() {
            return Set.of(Capability.RESPONSE_FORMAT_JSON_SCHEMA);
        }
    }

    private final FallbackCircuitBreaker breaker =
            new FallbackCircuitBreaker("test", 3, Duration.ofMinutes(5), Clock.systemUTC());
    private final ChatRequest request = ChatRequest.builder().messages(UserMessage.from("hola")).build();

    private FallbackChatModel model(ChatModel primary, ChatModel fallback) {
        return new FallbackChatModel(primary, fallback, breaker,
                () -> FallbackUsage.record(FallbackUsage.ROUTER, FallbackUsage.GEMINI_FALLBACK));
    }

    @Test
    @DisplayName("a quota error is answered by the fallback with the same request, and recorded in the turn")
    void quotaGoesToFallback() {
        FakeModel primary = FakeModel.failing(new RateLimitException("GenerateRequestsPerDayPerProject"));
        FakeModel fallback = FakeModel.answering("ok");
        FallbackUsage usage = FallbackUsage.newTurn();

        try (Scope ignored = usage.attachTo(Context.current()).makeCurrent()) {
            assertThat(model(primary, fallback).chat(request).aiMessage().text()).isEqualTo("ok");
        }

        assertThat(fallback.requests).containsExactly(request);
        assertThat(usage.backends()).containsEntry(FallbackUsage.ROUTER, FallbackUsage.GEMINI_FALLBACK);
    }

    @Test
    @DisplayName("while the circuit is open the primary is not called")
    void openCircuitSkipsPrimary() {
        FakeModel primary = FakeModel.failing(new InternalServerException("overloaded"));
        FallbackChatModel model = model(primary, FakeModel.answering("ok"));

        for (int i = 0; i < 4; i++) {
            model.chat(request);
        }

        assertThat(breaker.state()).isEqualTo(State.OPEN);
        assertThat(primary.requests).hasSize(3);
    }

    @Test
    @DisplayName("429, 5xx, timeouts and I/O errors count; a rejected request, key or model name does not")
    void whichFailuresCount() {
        assertThat(List.of(new RateLimitException("429"), new InternalServerException("500"),
                new TimeoutException("slow"), new HttpException(429, "quota"), new HttpException(503, "busy"),
                new UncheckedIOException(new IOException("reset")), new RuntimeException(new IOException("refused"))))
                .allMatch(FallbackChatModel::unavailable);
        assertThat(List.of(new InvalidRequestException("400"), new AuthenticationException("401"),
                new ModelNotFoundException("404"), new HttpException(404, "missing"), new IllegalStateException("bug")))
                .noneMatch(FallbackChatModel::unavailable);
    }

    @Test
    @DisplayName("a failure that does not count is rethrown without calling the fallback or opening the circuit")
    void otherFailuresAreRethrown() {
        InvalidRequestException rejected = new InvalidRequestException("400");
        FakeModel fallback = FakeModel.answering("ok");
        FallbackChatModel model = model(FakeModel.failing(rejected), fallback);

        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> model.chat(request)).isSameAs(rejected);
        }

        assertThat(fallback.requests).isEmpty();
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
    }

    @Test
    @DisplayName("when both fail the fallback's error reaches the caller, with the primary's suppressed")
    void bothFail() {
        RateLimitException first = new RateLimitException("primary");
        RateLimitException second = new RateLimitException("fallback");

        assertThatThrownBy(() -> model(FakeModel.failing(first), FakeModel.failing(second)).chat(request))
                .isSameAs(second)
                .satisfies(e -> assertThat(e.getSuppressed()).containsExactly(first));
    }

    @Test
    @DisplayName("the router gets its structured decision from the fallback, asking for the same JSON schema")
    void structuredRouterOutput() {
        FakeModel primary = FakeModel.failing(new RateLimitException("429"));
        FakeModel fallback = FakeModel.answering("{\"intent\":\"TRACKING\",\"orderId\":1001}");

        RouterDecision decision = new GeminiIntentClassifier(model(primary, fallback), new IntentPromptAssembler())
                .classify("donde esta el 1001", "", "", "", "", "");

        assertThat(decision.intent()).isEqualTo("TRACKING");
        assertThat(fallback.requests.get(0).responseFormat().type()).isEqualTo(ResponseFormatType.JSON);
        assertThat(fallback.requests.get(0).responseFormat().jsonSchema()).isNotNull();
        assertThat(fallback.requests).isEqualTo(primary.requests);
    }
}
