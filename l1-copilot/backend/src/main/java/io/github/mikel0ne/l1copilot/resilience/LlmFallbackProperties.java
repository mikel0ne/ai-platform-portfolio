package io.github.mikel0ne.l1copilot.resilience;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "copilot.llm-fallback")
public record LlmFallbackProperties(@DefaultValue("true") boolean enabled,
                                    @DefaultValue("gemini-3.1-flash-lite") String model) {

    public boolean appliesTo(String primaryModel) {
        return enabled && !model.equals(primaryModel);
    }
}
