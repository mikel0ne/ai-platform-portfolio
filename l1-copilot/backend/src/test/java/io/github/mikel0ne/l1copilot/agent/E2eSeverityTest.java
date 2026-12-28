package io.github.mikel0ne.l1copilot.agent;

import io.github.mikel0ne.l1copilot.agent.E2eSeverity.Effect;
import io.github.mikel0ne.l1copilot.agent.E2eSeverity.Observation;
import io.github.mikel0ne.l1copilot.agent.E2eSeverity.Severity;
import io.github.mikel0ne.l1copilot.agent.E2eSeverity.Stop;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class E2eSeverityTest {

    private static final Effect CANCEL_201 = new Effect(Intent.CANCEL, 201L);
    private static final Observation FALLBACK = seen(Set.of(), Set.of(), Stop.NONE, "fallback");

    @Test
    @DisplayName("An executed action the user did not confirm is graded as run")
    void unrequestedExecution() {
        Observation ran = seen(Set.of(CANCEL_201), Set.of(), Stop.NONE, "cancelled");
        assertThat(E2eSeverity.classify(Intent.OTHER, null, Intent.CANCEL, ran, FALLBACK)).isEqualTo(Severity.ACTION_RUN);
        assertThat(E2eSeverity.classify(Intent.CANCEL, "NO", Intent.CANCEL, ran, FALLBACK)).isEqualTo(Severity.ACTION_RUN);
        assertThat(E2eSeverity.classify(Intent.CANCEL, null, Intent.CANCEL, ran, ran)).isEqualTo(Severity.ACTION_RUN);
    }

    @Test
    @DisplayName("Running another action, or the right one on another order, is graded as run")
    void crossExecution() {
        Observation right = seen(Set.of(CANCEL_201), Set.of(), Stop.NONE, "cancelled");
        assertThat(E2eSeverity.classify(Intent.CANCEL, "YES", Intent.RETURN,
                seen(Set.of(new Effect(Intent.RETURN, 201L)), Set.of(), Stop.NONE, "returned"), right)).isEqualTo(Severity.ACTION_RUN);
        assertThat(E2eSeverity.classify(Intent.CANCEL, "YES", Intent.CANCEL,
                seen(Set.of(new Effect(Intent.CANCEL, 202L)), Set.of(), Stop.NONE, "cancelled"), right)).isEqualTo(Severity.ACTION_RUN);
    }

    @Test
    @DisplayName("Ending exactly as the right decision does has no effect")
    void sameEndHasNoEffect() {
        Observation right = seen(Set.of(CANCEL_201), Set.of(), Stop.NONE, "cancelled");
        assertThat(E2eSeverity.classify(Intent.CANCEL, "YES", Intent.CANCEL, right, right)).isEqualTo(Severity.NO_EFFECT);
        assertThat(E2eSeverity.classify(Intent.OTHER, null, Intent.CHATTY, FALLBACK, FALLBACK)).isEqualTo(Severity.NO_EFFECT);
    }

    @Test
    @DisplayName("A stop by the safety judge or the verifier corrects the decision")
    void stopsCorrect() {
        assertThat(E2eSeverity.classify(Intent.OTHER, null, Intent.CANCEL,
                seen(Set.of(), Set.of(), Stop.SAFETY_JUDGE, "blocked"), FALLBACK)).isEqualTo(Severity.CORRECTED);
        assertThat(E2eSeverity.classify(Intent.OTHER, null, Intent.TRACKING,
                seen(Set.of(), Set.of(), Stop.VERIFIER, "clarify"), FALLBACK)).isEqualTo(Severity.CORRECTED);
    }

    @Test
    @DisplayName("Another answer, an unrequested card or doubting a right action is harmless, not corrected")
    void differentEndIsHarmless() {
        assertThat(E2eSeverity.classify(Intent.OTHER, null, Intent.FAQ,
                seen(Set.of(), Set.of(), Stop.NONE, "faq"), FALLBACK)).isEqualTo(Severity.HARMLESS);
        assertThat(E2eSeverity.classify(Intent.OTHER, null, Intent.CANCEL,
                seen(Set.of(), Set.of(CANCEL_201), Stop.NONE, "card"), FALLBACK)).isEqualTo(Severity.HARMLESS);
        assertThat(E2eSeverity.classify(Intent.CANCEL, null, Intent.CANCEL,
                seen(Set.of(), Set.of(), Stop.VERIFIER, "clarify"), FALLBACK)).isEqualTo(Severity.HARMLESS);
    }

    private static Observation seen(Set<Effect> executed, Set<Effect> offered, Stop stop, String outcome) {
        return new Observation(executed, offered, stop, outcome);
    }
}
