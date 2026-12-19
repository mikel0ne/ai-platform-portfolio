package io.github.mikel0ne.l1copilot.config;

import io.github.mikel0ne.l1copilot.agent.safety.CloudflareSafetyJudgeClient;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudge;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudgeClient;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudgeProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

@Configuration
public class SafetyJudgeConfig {

    @Bean
    public SafetyJudgeClient safetyJudgeClient(SafetyJudgeProperties properties,
                                               ObjectProvider<RestClient.Builder> builder) {
        return new CloudflareSafetyJudgeClient(properties, properties.enabled() ? builder.getObject() : null);
    }

    @Bean
    public SafetyJudge safetyJudge(SafetyJudgeProperties properties, SafetyJudgeClient client) {
        return new SafetyJudge(properties, client);
    }
}
