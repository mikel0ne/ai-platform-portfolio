package io.github.mikel0ne.l1copilot.agent.llm;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.Locale;

@ConfigurationProperties(prefix = "copilot.verifier")
public record VerifierProperties(@DefaultValue("gemini") Backend backend,
                                 @DefaultValue("0.9") double sureThreshold) {

    public VerifierProperties {
        if (sureThreshold < 0 || sureThreshold > 1) {
            throw new IllegalArgumentException("copilot.verifier.sure-threshold must be between 0 and 1");
        }
    }

    public enum Backend {
        GEMINI, CLEF_2;

        public boolean isClef() {
            return this == CLEF_2;
        }

        public String model() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }
    }
}
