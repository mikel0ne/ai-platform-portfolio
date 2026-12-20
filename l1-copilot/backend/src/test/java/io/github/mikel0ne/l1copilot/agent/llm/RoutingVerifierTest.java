package io.github.mikel0ne.l1copilot.agent.llm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class RoutingVerifierTest {

    private final RoutingVerifier routing = new RoutingVerifier(
            (m, i, f, s) -> new Verifier.Decision("SURE", "read " + s.orderChoiceFor()),
            (m, i, f, s) -> new Verifier.Decision("REJECT", "action"));

    @Test
    void trackingGoesToTheReadJudge() {
        assertThat(routing.verify("¿dónde está mi pedido?", "TRACKING", "(ninguno)").reason()).isEqualTo("read null");
    }

    @ParameterizedTest
    @ValueSource(strings = {"CANCEL", "RETURN", "SUPPORT", "TICKETS", "FAQ", "CHATTY", "OTHER", "NONE", "tracking", ""})
    void everythingElseGoesToTheActionJudge(String intent) {
        assertThat(routing.verify("x", intent, "(ninguno)").reason()).isEqualTo("action");
    }

    @Test
    void nullIntentGoesToTheActionJudge() {
        assertThat(routing.verify("x", null, "(ninguno)").reason()).isEqualTo("action");
    }

    @Test
    void passesTheStageToTheJudge() {
        assertThat(routing.verify("el 456", "TRACKING", "#456", Verifier.Stage.orderChoice("TRACKING")).reason())
                .isEqualTo("read TRACKING");
    }

    @Test
    void passesTheVerdictThroughUntouched() {
        assertThat(routing.verify("x", "CANCEL", "#200").verdict()).isEqualTo("REJECT");
    }
}
