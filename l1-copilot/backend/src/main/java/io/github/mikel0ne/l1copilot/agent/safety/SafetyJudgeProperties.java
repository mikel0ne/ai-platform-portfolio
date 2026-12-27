package io.github.mikel0ne.l1copilot.agent.safety;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.Locale;

// Off unless configured, so a test context or a start without credentials never calls Cloudflare.
@ConfigurationProperties(prefix = "copilot.safety-judge")
public record SafetyJudgeProperties(@DefaultValue("false") boolean enabled,
                                    @DefaultValue("enforce") Mode mode,
                                    @DefaultValue("clef-2") Backend backend,
                                    @DefaultValue("v2b") PromptVersion prompt,
                                    @DefaultValue("0.02") double threshold,
                                    @DefaultValue("2500ms") Duration timeout,
                                    @DefaultValue("3") int maxConsecutiveBlocks,
                                    @DefaultValue Fallback fallback) {

    public SafetyJudgeProperties(boolean enabled, Mode mode, Backend backend, PromptVersion prompt, double threshold,
                                 Duration timeout, int maxConsecutiveBlocks) {
        this(enabled, mode, backend, prompt, threshold, timeout, maxConsecutiveBlocks, new Fallback(true, FallbackBackend.GEMINI,
                Fallback.DEFAULT_MODEL, Duration.ofMillis(5000)));
    }

    @ConstructorBinding
    public SafetyJudgeProperties {
        if (threshold < 0 || threshold > 1) {
            throw new IllegalArgumentException("copilot.safety-judge.threshold must be between 0 and 1");
        }
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("copilot.safety-judge.timeout must be positive");
        }
        if (maxConsecutiveBlocks < 1) {
            throw new IllegalArgumentException("copilot.safety-judge.max-consecutive-blocks must be at least 1");
        }
    }

    /**
     * What answers when Clef fails: the model named here, asked the same prompt for a yes or a no. The threshold only applies
     * to a decision model, which answers with a probability.
     */
    public record Fallback(@DefaultValue("true") boolean enabled,
                           @DefaultValue("gemini") FallbackBackend backend,
                           @DefaultValue(DEFAULT_MODEL) String model,
                           @DefaultValue("5000ms") Duration timeout,
                           @DefaultValue("0.5") double threshold) {

        public static final String DEFAULT_MODEL = "gemini-3.1-flash-lite";

        public Fallback(boolean enabled, FallbackBackend backend, String model, Duration timeout) {
            this(enabled, backend, model, timeout, 0.5);
        }

        @ConstructorBinding
        public Fallback {
            if (threshold < 0 || threshold > 1) {
                throw new IllegalArgumentException("copilot.safety-judge.fallback.threshold must be between 0 and 1");
            }
            if (model == null || model.isBlank()) {
                throw new IllegalArgumentException("copilot.safety-judge.fallback.model must not be blank");
            }
            if (timeout.isNegative() || timeout.isZero()) {
                throw new IllegalArgumentException("copilot.safety-judge.fallback.timeout must be positive");
            }
        }
    }

    public enum FallbackBackend {
        GEMINI, GEMINI_DECISION
    }

    public enum Mode {
        OFF, SHADOW, ENFORCE
    }

    public enum Backend {
        CLEF_2, CLEF_FLASH;

        public String model() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }
    }

    public enum PromptVersion {
        V1, V2, V2B;

        public String resource() {
            return "/prompts/safety_judge_" + name().toLowerCase(Locale.ROOT) + ".txt";
        }
    }
}
