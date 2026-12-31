package io.github.mikel0ne.autoops.config;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("autoops.translation")
public record TranslationProperties(@NotBlank String model) {
}
