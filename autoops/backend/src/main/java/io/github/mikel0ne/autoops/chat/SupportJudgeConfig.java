package io.github.mikel0ne.autoops.chat;

import io.github.mikel0ne.autoops.config.HttpClientProperties;
import io.github.mikel0ne.autoops.config.LlmProperties;
import io.github.mikel0ne.autoops.config.RestClients;
import io.github.mikel0ne.autoops.llm.decision.GeminiDecisionClient;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTracing;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

import java.time.Duration;

@Configuration
class SupportJudgeConfig {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

    @Bean
    SupportJudge supportJudge(SupportJudgeProperties properties, LlmProperties llm, LangfuseTracing tracing) {
        boolean enabled = StringUtils.hasText(llm.apiKey()) && StringUtils.hasText(properties.model());
        GeminiDecisionClient client = enabled ? new GeminiDecisionClient(llm.apiKey(), properties.model(),
                RestClients.builder(new HttpClientProperties(CONNECT_TIMEOUT, properties.timeout()))) : null;
        return new SupportJudge(client, properties, tracing);
    }
}
