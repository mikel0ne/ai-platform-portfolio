package io.github.mikel0ne.l1copilot.agent.llm;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.Locale;

@ConfigurationProperties(prefix = "copilot.verifier")
public record VerifierProperties(@DefaultValue("clef-2") Backend backend,
                                 @DefaultValue("0.9") double sureThreshold,
                                 @DefaultValue Fallback fallback) {

    public VerifierProperties(Backend backend, double sureThreshold) {
        this(backend, sureThreshold, new Fallback(true, Fallback.DEFAULT_MODEL));
    }

    @ConstructorBinding
    public VerifierProperties {
        if (sureThreshold < 0 || sureThreshold > 1) {
            throw new IllegalArgumentException("copilot.verifier.sure-threshold must be between 0 and 1");
        }
    }

    /** The Gemini model named here answers when Clef fails or its circuit is open, not the router's model. */
    public record Fallback(@DefaultValue("true") boolean enabled,
                           @DefaultValue(DEFAULT_MODEL) String model) {

        public static final String DEFAULT_MODEL = "gemini-3.1-flash-lite";

        public Fallback(boolean enabled) {
            this(enabled, DEFAULT_MODEL);
        }

        @ConstructorBinding
        public Fallback {
            if (model == null || model.isBlank()) {
                throw new IllegalArgumentException("copilot.verifier.fallback.model must not be blank");
            }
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
