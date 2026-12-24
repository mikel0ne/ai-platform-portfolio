package io.github.mikel0ne.l1copilot.config;

import dev.langchain4j.model.chat.ChatModel;
import io.github.mikel0ne.l1copilot.observability.LangfuseProperties;
import io.github.mikel0ne.l1copilot.resilience.CircuitBreakerProperties;
import io.github.mikel0ne.l1copilot.resilience.FallbackChatModel;
import io.github.mikel0ne.platform.commons.resilience.GoogleAiFailureClassifier;
import io.github.mikel0ne.l1copilot.resilience.LlmFallbackProperties;
import io.github.mikel0ne.l1copilot.resilience.LlmRetryProperties;
import io.github.mikel0ne.platform.commons.resilience.RetryingChatModel;
import io.opentelemetry.api.OpenTelemetry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ChatModelFallbackConfigTest {

    private static ChatModel deterministic(String primary, LlmFallbackProperties fallback) {
        ChatModelConfig config = new ChatModelConfig(OpenTelemetry.noop().getTracer("test"),
                mock(LangfuseProperties.class),
                new LlmRetryProperties(true, 4, Duration.ofSeconds(2), Duration.ofSeconds(20), Duration.ofSeconds(70)),
                new GoogleAiFailureClassifier(), fallback, new CircuitBreakerProperties(3, Duration.ofMinutes(5)));
        CacheProperties cache = mock(CacheProperties.class);
        when(cache.isCacheEnabled()).thenReturn(false);
        return config.chatModel(new LangChain4jProperties("test-key", primary, null, null, null, null), cache, null);
    }

    @Test
    @DisplayName("the primary is wrapped only when the fallback is on and is another model")
    void wrapping() {
        LlmFallbackProperties on = new LlmFallbackProperties(true, "gemini-3.1-flash-lite");

        assertThat(deterministic("gemini-flash-lite-latest", on)).isInstanceOf(FallbackChatModel.class);
        assertThat(deterministic("gemini-3.1-flash-lite", on)).isInstanceOf(RetryingChatModel.class);
        assertThat(deterministic("gemini-flash-lite-latest",
                new LlmFallbackProperties(false, "gemini-3.1-flash-lite"))).isInstanceOf(RetryingChatModel.class);
    }

    @Test
    @DisplayName("copilot.llm-fallback binds from the configuration")
    void binding() {
        LlmFallbackProperties bound = new Binder(new MapConfigurationPropertySource(Map.of(
                "copilot.llm-fallback.enabled", "false", "copilot.llm-fallback.model", "gemini-x")))
                .bind("copilot.llm-fallback", LlmFallbackProperties.class).get();

        assertThat(bound).isEqualTo(new LlmFallbackProperties(false, "gemini-x"));
    }
}
