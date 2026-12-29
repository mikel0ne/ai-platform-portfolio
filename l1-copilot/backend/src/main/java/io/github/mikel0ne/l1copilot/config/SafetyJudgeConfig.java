package io.github.mikel0ne.l1copilot.config;

import io.github.mikel0ne.l1copilot.agent.cloudflare.DecisionTransport;
import io.github.mikel0ne.l1copilot.agent.cloudflare.GeminiDecisionTransport;
import io.github.mikel0ne.l1copilot.agent.cloudflare.CloudflareClefTransport;
import io.github.mikel0ne.l1copilot.agent.cloudflare.CloudflareProperties;
import io.github.mikel0ne.l1copilot.agent.safety.DecisionSafetyJudgeClient;
import io.github.mikel0ne.l1copilot.agent.safety.FallbackSafetyJudgeClient;
import io.github.mikel0ne.l1copilot.agent.safety.GeminiSafetyJudgeClient;
import io.github.mikel0ne.l1copilot.agent.safety.RetryingSafetyJudgeClient;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudge;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudgeClient;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudgeProperties;
import io.github.mikel0ne.l1copilot.resilience.CircuitBreakerProperties;
import io.github.mikel0ne.platform.commons.resilience.FallbackCircuitBreaker;
import io.github.mikel0ne.l1copilot.resilience.LlmRetryProperties;
import io.github.mikel0ne.l1copilot.observability.LangfuseModelTracing;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

@Configuration
@Slf4j
public class SafetyJudgeConfig {

    @Bean
    @Primary
    public DecisionTransport clefTransport(CloudflareProperties cloudflare, ObjectProvider<RestClient.Builder> builder) {
        return new CloudflareClefTransport(cloudflare, builder::getObject);
    }

    @Bean
    public DecisionTransport geminiDecisionTransport(LangChain4jProperties gemini, ObjectProvider<RestClient.Builder> builder) {
        return new GeminiDecisionTransport(gemini.apiKey(), builder::getObject);
    }

    @Bean
    public GeminiFallbackModels geminiFallbackModels(LangChain4jProperties gemini, LangfuseModelTracing tracing) {
        return new GeminiFallbackModels(gemini.apiKey(), tracing);
    }

    @Bean
    public SafetyJudgeClient safetyJudgeClient(SafetyJudgeProperties properties, DecisionTransport transport,
                                               LangChain4jProperties gemini, GeminiFallbackModels fallbackModels,
                                               CircuitBreakerProperties breaker, LlmRetryProperties retry,
                                               LangfuseModelTracing tracing,
                                               @Qualifier("geminiDecisionTransport") DecisionTransport decisions) {
        SafetyJudgeClient client = safetyJudgeClientFor(properties, tracing.traced(transport, LangfuseModelTracing.JUDGE), gemini,
                fallbackModels, breaker, tracing.traced(decisions, LangfuseModelTracing.JUDGE));
        return retry.enabled()
                ? new RetryingSafetyJudgeClient(client, retry.maxAttempts(), retry.transientDelay(), retry.maxTransientDelay())
                : client;
    }

    static SafetyJudgeClient safetyJudgeClientFor(SafetyJudgeProperties properties, DecisionTransport transport,
                                                  LangChain4jProperties gemini, GeminiFallbackModels fallbackModels,
                                                  CircuitBreakerProperties breaker, DecisionTransport decisions) {
        SafetyJudgeClient clef = new DecisionSafetyJudgeClient(properties, transport);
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
        SafetyJudgeClient second = fallback.backend() == SafetyJudgeProperties.FallbackBackend.GEMINI_DECISION
                ? new DecisionSafetyJudgeClient(fallback.model(), decisions, fallback.threshold())
                : new GeminiSafetyJudgeClient(fallbackModels.get(fallback.model(), LangfuseModelTracing.JUDGE));
        return new FallbackSafetyJudgeClient(clef, second,
                new FallbackCircuitBreaker("safety-judge", breaker.failureThreshold(), breaker.openDuration()), properties.timeout(), fallback.timeout());
    }

    @Bean
    public SafetyJudge safetyJudge(SafetyJudgeProperties properties, SafetyJudgeClient client) {
        return new SafetyJudge(properties, client);
    }
}
