package io.github.mikel0ne.l1copilot.agent.router;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.Locale;

@ConfigurationProperties(prefix = "copilot.router")
public record RouterProperties(@DefaultValue("clef-2") Backend backend,
                               @DefaultValue Cloudflare cloudflare) {

    public enum Backend {
        CLEF_2, GEMINI;

        public String model() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }

        public boolean isClef() {
            return this == CLEF_2;
        }
    }

    public record Cloudflare(String accountId, String apiToken) {

        public boolean hasCredentials() {
            return accountId != null && !accountId.isBlank() && apiToken != null && !apiToken.isBlank();
        }
    }
}
