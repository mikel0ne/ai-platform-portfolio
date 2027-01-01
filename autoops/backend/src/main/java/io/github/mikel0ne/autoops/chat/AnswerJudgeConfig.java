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
import java.util.List;

@Configuration
class AnswerJudgeConfig {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

    @Bean
    AnswerJudge answerJudge(AnswerJudgeProperties properties, LlmProperties llm, LangfuseTracing tracing) {
        HttpClientProperties http = new HttpClientProperties(CONNECT_TIMEOUT, properties.timeout());
        List<AnswerJudge.Judge> judges = properties.models().stream()
                .filter(model -> StringUtils.hasText(llm.apiKey()) && StringUtils.hasText(model.name()))
                .map(model -> new AnswerJudge.Judge(new GeminiDecisionClient(llm.apiKey(), model.name(), RestClients.builder(http)), model))
                .toList();
        return new AnswerJudge(judges, tracing);
    }
}
