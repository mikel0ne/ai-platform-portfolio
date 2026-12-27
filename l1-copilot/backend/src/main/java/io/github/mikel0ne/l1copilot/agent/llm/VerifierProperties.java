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

    /**
     * What answers when the backend fails or its circuit is open: Clef, or the Gemini model named here (not the router's).
     * The model is also what answers when the Clef fallback has no credentials.
     */
    public record Fallback(@DefaultValue("true") boolean enabled,
                           @DefaultValue("gemini") FallbackBackend backend,
                           @DefaultValue(DEFAULT_MODEL) String model) {

        public static final String DEFAULT_MODEL = "gemini-3.1-flash-lite";

        public Fallback(boolean enabled) {
            this(enabled, DEFAULT_MODEL);
        }

        public Fallback(boolean enabled, String model) {
            this(enabled, FallbackBackend.GEMINI, model);
        }

        @ConstructorBinding
        public Fallback {
            if (model == null || model.isBlank()) {
                throw new IllegalArgumentException("copilot.verifier.fallback.model must not be blank");
            }
        }
    }

    public enum FallbackBackend {
        GEMINI, CLEF_2
    }

    public enum Backend {
        GEMINI, CLEF_2, GEMINI_DECISION_2;

        public boolean isDecisionModel() {
            return this != GEMINI;
        }

        public String model() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }
    }
}
