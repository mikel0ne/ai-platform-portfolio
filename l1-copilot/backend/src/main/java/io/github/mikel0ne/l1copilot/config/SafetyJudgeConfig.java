package io.github.mikel0ne.l1copilot.config;

import io.github.mikel0ne.l1copilot.agent.cloudflare.ClefTransport;
import io.github.mikel0ne.l1copilot.agent.cloudflare.CloudflareClefTransport;
import io.github.mikel0ne.l1copilot.agent.cloudflare.CloudflareProperties;
import io.github.mikel0ne.l1copilot.agent.safety.CloudflareSafetyJudgeClient;
import io.github.mikel0ne.l1copilot.agent.safety.FallbackSafetyJudgeClient;
import io.github.mikel0ne.l1copilot.agent.safety.GeminiSafetyJudgeClient;
import io.github.mikel0ne.l1copilot.agent.safety.RetryingSafetyJudgeClient;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudge;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudgeClient;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudgeProperties;
import io.github.mikel0ne.l1copilot.resilience.CircuitBreakerProperties;
import io.github.mikel0ne.l1copilot.resilience.FallbackCircuitBreaker;
import io.github.mikel0ne.l1copilot.resilience.LlmRetryProperties;
import io.github.mikel0ne.l1copilot.observability.LangfuseModelTracing;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

@Configuration
@Slf4j
public class SafetyJudgeConfig {

    @Bean
    public ClefTransport clefTransport(CloudflareProperties cloudflare, ObjectProvider<RestClient.Builder> builder) {
        return new CloudflareClefTransport(cloudflare, builder::getObject);
    }

    @Bean
    public GeminiFallbackModels geminiFallbackModels(LangChain4jProperties gemini, LangfuseModelTracing tracing) {
        return new GeminiFallbackModels(gemini.apiKey(), tracing);
    }

    @Bean
    public SafetyJudgeClient safetyJudgeClient(SafetyJudgeProperties properties, ClefTransport transport,
                                               LangChain4jProperties gemini, GeminiFallbackModels fallbackModels,
                                               CircuitBreakerProperties breaker, LlmRetryProperties retry,
                                               LangfuseModelTracing tracing) {
        SafetyJudgeClient client = safetyJudgeClientFor(properties, tracing.traced(transport, LangfuseModelTracing.JUDGE), gemini, fallbackModels, breaker);
        return retry.enabled()
                ? new RetryingSafetyJudgeClient(client, retry.maxAttempts(), retry.transientDelay(), retry.maxTransientDelay())
                : client;
    }

    static SafetyJudgeClient safetyJudgeClientFor(SafetyJudgeProperties properties, ClefTransport transport,
                                                  LangChain4jProperties gemini, GeminiFallbackModels fallbackModels,
                                                  CircuitBreakerProperties breaker) {
        SafetyJudgeClient clef = new CloudflareSafetyJudgeClient(properties, transport);
        SafetyJudgeProperties.Fallback fallback = properties.fallback();
        if (!fallback.enabled() || !StringUtils.hasText(gemini.apiKey())) {
            return clef;
        }
        if (!clef.isConfigured()) {
            log.warn("Safety judge backend {} needs CLOUDFLARE_ACCOUNT_ID / CLOUDFLARE_API_TOKEN: using {} instead",
                    properties.backend().model(), fallback.model());
        }
        log.info("Safety judge fallback: {} (circuit opens after {} failures for {} s)", fallback.model(),
                breaker.failureThreshold(), breaker.openDuration().toSeconds());
        return new FallbackSafetyJudgeClient(clef, new GeminiSafetyJudgeClient(fallbackModels.get(fallback.model(), LangfuseModelTracing.JUDGE)),
                new FallbackCircuitBreaker("safety-judge", breaker), properties.timeout(), fallback.timeout());
    }

    @Bean
    public SafetyJudge safetyJudge(SafetyJudgeProperties properties, SafetyJudgeClient client) {
        return new SafetyJudge(properties, client);
    }
}
