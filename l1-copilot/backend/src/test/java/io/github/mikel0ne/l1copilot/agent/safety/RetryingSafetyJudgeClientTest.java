package io.github.mikel0ne.l1copilot.agent.safety;

import dev.langchain4j.exception.RateLimitException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RetryingSafetyJudgeClientTest {

    private final AtomicInteger calls = new AtomicInteger();

    private SafetyJudgeClient failingTimes(int failures) {
        return (prompt, turn) -> {
            if (calls.incrementAndGet() <= failures) {
                throw new SafetyJudgeException("down");
            }
            return 0.5;
        };
    }

    private static RetryingSafetyJudgeClient retrying(SafetyJudgeClient delegate) {
        return new RetryingSafetyJudgeClient(delegate, 4, Duration.ofMillis(1), Duration.ofMillis(2));
    }

    @Test
    @DisplayName("A later attempt that answers gives the verdict")
    void retriesUntilAnswered() {
        assertThat(retrying(failingTimes(3)).manipulationProbability("p", "t")).isEqualTo(0.5);
        assertThat(calls).hasValue(4);
    }

    @Test
    @DisplayName("After the last attempt the failure reaches the judge")
    void givesUpAfterMaxAttempts() {
        RetryingSafetyJudgeClient client = retrying(failingTimes(10));

        assertThatThrownBy(() -> client.manipulationProbability("p", "t")).isInstanceOf(SafetyJudgeException.class);
        assertThat(calls).hasValue(4);
    }

    @Test
    @DisplayName("A spent daily quota is not asked again unless the primary may still recover")
    void dailyQuotaIsNotRetried() {
        SafetyJudgeException exhausted = new SafetyJudgeException("Gemini judge call failed",
                new RateLimitException("quotaId: GenerateRequestsPerDayPerProject"));
        SafetyJudgeClient skippedPrimary = (prompt, turn) -> {
            calls.incrementAndGet();
            throw exhausted;
        };

        assertThatThrownBy(() -> retrying(skippedPrimary).manipulationProbability("p", "t")).isSameAs(exhausted);
        assertThat(calls).hasValue(1);

        exhausted.addSuppressed(new SafetyJudgeException("No answer within 2000 ms"));
        calls.set(0);
        assertThatThrownBy(() -> retrying(skippedPrimary).manipulationProbability("p", "t")).isSameAs(exhausted);
        assertThat(calls).hasValue(4);
    }

    @Test
    @DisplayName("The budget covers every attempt and the waits between them")
    void budgetCoversEveryAttempt() {
        assertThat(retrying(failingTimes(0)).budget(Duration.ofMillis(100))).isEqualTo(Duration.ofMillis(405));
    }
}
