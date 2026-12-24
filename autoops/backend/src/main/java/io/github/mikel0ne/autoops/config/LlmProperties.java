package io.github.mikel0ne.autoops.config;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties("autoops.llm")
public record LlmProperties(
        @NotBlank String provider,
        String apiKey,
        @NotBlank String chatModelName,
        @NotBlank String embeddingModelName,
        Duration timeout,
        Integer maxRetries,
        Double temperature,
        OpenAiCompatible openaiCompatible
) {
    // When base-url is set, chat calls go to that endpoint; embeddings stay with Gemini, whose vectors are indexed.
    public record OpenAiCompatible(String baseUrl, String apiKey) {
    }

    public LlmProperties {
        if (timeout == null) timeout = Duration.ofSeconds(30);
        if (maxRetries == null) maxRetries = 2;
        if (temperature == null) temperature = 0.2;
    }
}
