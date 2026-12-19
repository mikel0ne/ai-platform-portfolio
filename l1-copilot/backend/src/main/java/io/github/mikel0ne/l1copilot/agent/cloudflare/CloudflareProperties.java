package io.github.mikel0ne.l1copilot.agent.cloudflare;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "copilot.cloudflare")
public record CloudflareProperties(String accountId, String apiToken) {

    public boolean hasCredentials() {
        return accountId != null && !accountId.isBlank() && apiToken != null && !apiToken.isBlank();
    }
}
