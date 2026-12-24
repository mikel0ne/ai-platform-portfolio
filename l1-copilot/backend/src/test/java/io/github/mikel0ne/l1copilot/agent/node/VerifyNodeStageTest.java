package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.llm.Verifier;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class VerifyNodeStageTest {

    private static final List<String> OFFERED = List.of(
            "#456 Ratón inalámbrico (PAID, pedido el 2026-12-10)",
            "#789 Teclado mecánico (PAID, pedido el 2026-12-12)");

    private static SupportState state(long proposed, List<String> candidates) {
        return state(proposed, candidates, "CANCEL");
    }

    private static SupportState state(long proposed, List<String> candidates, String choiceFor) {
        Map<String, Object> data = new HashMap<>();
        data.put(SupportState.USER_ID, "u-001");
        data.put(SupportState.INTENT, "CANCEL");
        data.put(SupportState.CHOICE_FOR, choiceFor);
        data.put(SupportState.PROPOSED_ORDER_ID, proposed);
        data.put(SupportState.CANDIDATES, candidates);
        return new SupportState(data);
    }

    @Test
    void choosingAnOfferedOrderIsAnOrderChoiceForTheIntent() {
        assertThat(VerifyNode.stage(state(456L, OFFERED))).isEqualTo(Verifier.Stage.orderChoice("CANCEL"));
    }

    @Test
    void theOfferedListIsNoChoiceOnceTheRouterFoundNoChoicePending() {
        assertThat(VerifyNode.stage(state(456L, OFFERED, ""))).isEqualTo(Verifier.Stage.NONE);
    }

    @Test
    void anOrderThatWasNotOfferedIsNoChoice() {
        assertThat(VerifyNode.stage(state(999L, OFFERED))).isEqualTo(Verifier.Stage.NONE);
    }

    @Test
    void withoutAnOfferedListThereIsNoChoice() {
        assertThat(VerifyNode.stage(state(456L, List.of()))).isEqualTo(Verifier.Stage.NONE);
    }

    @Test
    void withoutAProposedOrderThereIsNoChoice() {
        assertThat(VerifyNode.stage(state(0L, OFFERED))).isEqualTo(Verifier.Stage.NONE);
    }
}
