package io.github.mikel0ne.l1copilot.config;

import io.github.mikel0ne.platform.commons.resilience.GoogleAiFailureClassifier;
import io.github.mikel0ne.platform.commons.resilience.LlmFailureClassifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class LlmResilienceConfig {

    @Bean
    public LlmFailureClassifier llmFailureClassifier() {
        return new GoogleAiFailureClassifier();
    }
}
