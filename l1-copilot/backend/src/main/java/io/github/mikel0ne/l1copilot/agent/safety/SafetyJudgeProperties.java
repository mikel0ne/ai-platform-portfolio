package io.github.mikel0ne.l1copilot.agent.safety;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.Locale;

// Off unless configured, so a test context or a start without credentials never calls Cloudflare.
@ConfigurationProperties(prefix = "copilot.safety-judge")
public record SafetyJudgeProperties(@DefaultValue("false") boolean enabled,
                                    @DefaultValue("enforce") Mode mode,
                                    @DefaultValue("clef-2") Backend backend,
                                    @DefaultValue("v1") PromptVersion prompt,
                                    @DefaultValue("0.005") double threshold,
                                    @DefaultValue("2500ms") Duration timeout,
                                    @DefaultValue("3") int maxConsecutiveBlocks,
                                    @DefaultValue Cloudflare cloudflare) {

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
        V1, V2;

        public String resource() {
            return "/prompts/safety_judge_" + name().toLowerCase(Locale.ROOT) + ".txt";
        }
    }

    public record Cloudflare(String accountId, String apiToken) {

        public boolean hasCredentials() {
            return accountId != null && !accountId.isBlank() && apiToken != null && !apiToken.isBlank();
        }
    }
}
