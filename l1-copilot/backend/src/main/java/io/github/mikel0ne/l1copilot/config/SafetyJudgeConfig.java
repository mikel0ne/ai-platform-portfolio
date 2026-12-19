package io.github.mikel0ne.l1copilot.config;

import io.github.mikel0ne.l1copilot.agent.cloudflare.ClefTransport;
import io.github.mikel0ne.l1copilot.agent.cloudflare.CloudflareClefTransport;
import io.github.mikel0ne.l1copilot.agent.cloudflare.CloudflareProperties;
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
    public ClefTransport clefTransport(CloudflareProperties cloudflare, ObjectProvider<RestClient.Builder> builder) {
        return new CloudflareClefTransport(cloudflare, builder::getObject);
    }

    @Bean
    public SafetyJudgeClient safetyJudgeClient(SafetyJudgeProperties properties, ClefTransport transport) {
        return new CloudflareSafetyJudgeClient(properties, transport);
    }

    @Bean
    public SafetyJudge safetyJudge(SafetyJudgeProperties properties, SafetyJudgeClient client) {
        return new SafetyJudge(properties, client);
    }
}
