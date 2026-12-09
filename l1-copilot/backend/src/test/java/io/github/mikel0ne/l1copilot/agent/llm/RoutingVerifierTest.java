package io.github.mikel0ne.l1copilot.agent.llm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class RoutingVerifierTest {

    private final RoutingVerifier routing = new RoutingVerifier(
            (m, i, f) -> new Verifier.Decision("SURE", "read"),
            (m, i, f) -> new Verifier.Decision("REJECT", "action"));

    @Test
    void trackingGoesToTheReadJudge() {
        assertThat(routing.verify("¿dónde está mi pedido?", "TRACKING", "(ninguno)").reason()).isEqualTo("read");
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
    void passesTheVerdictThroughUntouched() {
        assertThat(routing.verify("x", "CANCEL", "#200").verdict()).isEqualTo("REJECT");
    }
}
