package io.github.mikel0ne.autoops.security;

import jakarta.validation.constraints.NotEmpty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.util.Set;

@Validated
@ConfigurationProperties("autoops.tools")
public record ToolProperties(@NotEmpty Set<String> allowedNamespaces) {
}
