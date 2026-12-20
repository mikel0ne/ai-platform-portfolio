package io.github.mikel0ne.l1copilot.config;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.googleai.GeminiThinkingConfig;
import dev.langchain4j.model.googleai.GeminiThinkingConfig.GeminiThinkingLevel;
import dev.langchain4j.model.googleai.GoogleAiGeminiChatModel;
import io.github.mikel0ne.l1copilot.agent.cloudflare.ClefTransport;
import io.github.mikel0ne.l1copilot.agent.cloudflare.CloudflareClefTransport;
import io.github.mikel0ne.l1copilot.agent.cloudflare.CloudflareProperties;
import io.github.mikel0ne.l1copilot.agent.safety.CloudflareSafetyJudgeClient;
import io.github.mikel0ne.l1copilot.agent.safety.FallbackSafetyJudgeClient;
import io.github.mikel0ne.l1copilot.agent.safety.GeminiSafetyJudgeClient;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudge;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudgeClient;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudgeProperties;
import io.github.mikel0ne.l1copilot.resilience.CircuitBreakerProperties;
import io.github.mikel0ne.l1copilot.resilience.FallbackCircuitBreaker;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

import java.time.Duration;

@Configuration
@Slf4j
public class SafetyJudgeConfig {

    @Bean
    public ClefTransport clefTransport(CloudflareProperties cloudflare, ObjectProvider<RestClient.Builder> builder) {
        return new CloudflareClefTransport(cloudflare, builder::getObject);
    }

    @Bean
    public SafetyJudgeClient safetyJudgeClient(SafetyJudgeProperties properties, ClefTransport transport,
                                               LangChain4jProperties gemini, CircuitBreakerProperties breaker) {
        return safetyJudgeClientFor(properties, transport, gemini, breaker);
    }

    static SafetyJudgeClient safetyJudgeClientFor(SafetyJudgeProperties properties, ClefTransport transport,
                                                  LangChain4jProperties gemini, CircuitBreakerProperties breaker) {
        SafetyJudgeClient clef = new CloudflareSafetyJudgeClient(properties, transport);
        SafetyJudgeProperties.Fallback fallback = properties.fallback();
        if (!fallback.enabled() || !StringUtils.hasText(gemini.apiKey())) {
            return clef;
        }
        log.info("Safety judge fallback: {} (circuit opens after {} failures for {} s)", fallback.model(),
                breaker.failureThreshold(), breaker.openDuration().toSeconds());
        return new FallbackSafetyJudgeClient(clef, new GeminiSafetyJudgeClient(fallbackModel(fallback, gemini)),
                new FallbackCircuitBreaker("safety-judge", breaker));
    }

    // No retries of its own: the breaker already decides when to stop trusting a backend.
    private static ChatModel fallbackModel(SafetyJudgeProperties.Fallback fallback, LangChain4jProperties gemini) {
        return GoogleAiGeminiChatModel.builder()
                .apiKey(gemini.apiKey())
                .modelName(fallback.model())
                .temperature(0.0)
                .timeout(Duration.ofSeconds(10))
                .maxRetries(0)
                .thinkingConfig(GeminiThinkingConfig.builder().thinkingLevel(GeminiThinkingLevel.MINIMAL).build())
                .build();
    }

    @Bean
    public SafetyJudge safetyJudge(SafetyJudgeProperties properties, SafetyJudgeClient client) {
        return new SafetyJudge(properties, client);
    }
}
