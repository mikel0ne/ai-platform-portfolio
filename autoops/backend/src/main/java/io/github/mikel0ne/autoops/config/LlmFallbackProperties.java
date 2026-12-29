package io.github.mikel0ne.autoops.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("autoops.llm-fallback")
public record LlmFallbackProperties(@DefaultValue("true") boolean enabled,
                                    @DefaultValue("gemini-3.1-flash-lite") String model,
                                    @DefaultValue("3") int failureThreshold,
                                    @DefaultValue("5m") Duration openDuration) {

    public boolean appliesTo(String primaryModel) {
        return enabled && !model.equals(primaryModel);
    }
}
