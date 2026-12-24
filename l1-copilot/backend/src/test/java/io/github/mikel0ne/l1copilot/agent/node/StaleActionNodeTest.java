package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.ExecutedAction;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.UiAction;
import io.github.mikel0ne.l1copilot.service.OrderService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class StaleActionNodeTest {

    private final StaleActionNode node = new StaleActionNode(mock(OrderService.class));

    @Test
    @DisplayName("A stale action says nothing was done and changes no conversation state")
    void changesNothing() {
        Map<String, Object> updates = node.apply(new SupportState(new HashMap<>(Map.of(
                SupportState.ACTION, "CONFIRM_CANCEL", SupportState.ACTION_TARGET_ID, 200L))));

        assertThat(updates).containsOnlyKeys(SupportState.TOOL_RESULT);
        assertThat((String) updates.get(SupportState.TOOL_RESULT)).contains("no se ha ejecutado nada");
    }

    @Test
    @DisplayName("Only the last executed action, on the same target, gets its receipt back; the pending card is still shown")
    void onlyTheExecutedActionGetsItsReceipt() {
        var done = new ExecutedAction(UiAction.CONFIRM_CANCEL, 200L, "receipt", List.of(), List.of());
        Map<String, Object> pending = Map.of(SupportState.LAST_EXECUTED, done, SupportState.AWAITING, "RETURN_CONFIRM",
                SupportState.ORDER_ID, 789L);

        assertThat(node.apply(clicked(pending, "CONFIRM_CANCEL", 200L)))
                .containsEntry(SupportState.RECEIPT, "receipt").containsEntry(SupportState.PENDING_RETURN_ID, 789L);
        assertThat(node.apply(clicked(pending, "CONFIRM_CANCEL", 456L))).doesNotContainKey(SupportState.RECEIPT);
        assertThat(node.apply(clicked(pending, "ABORT_CANCEL", 200L))).doesNotContainKey(SupportState.RECEIPT);
    }

    private static SupportState clicked(Map<String, Object> state, String action, long target) {
        Map<String, Object> data = new HashMap<>(state);
        data.put(SupportState.ACTION, action);
        data.put(SupportState.ACTION_TARGET_ID, target);
        return new SupportState(data);
    }

    @Test
    @DisplayName("While a confirmation is pending its card is shown again, from the stored order and never the action's")
    void showsThePendingCardAgain() {
        Map<String, Object> updates = node.apply(new SupportState(new HashMap<>(Map.of(
                SupportState.ACTION, "CONFIRM_CANCEL", SupportState.ACTION_TARGET_ID, 999L,
                SupportState.AWAITING, "CANCEL_CONFIRM", SupportState.ORDER_ID, 200L))));

        assertThat(updates).containsEntry(SupportState.PENDING_CANCEL_ID, 200L);
        assertThat((String) updates.get(SupportState.TOOL_RESULT)).contains("#200").doesNotContain("999");
    }

    @Test
    @DisplayName("The fact explains the option is no longer current because the conversation moved on, without sounding like an error, and offers to continue")
    void explainsNaturallyAndOffersToContinue() {
        Map<String, Object> updates = node.apply(new SupportState(new HashMap<>(Map.of(
                SupportState.ACTION, "CONFIRM_CANCEL", SupportState.ACTION_TARGET_ID, 200L))));

        assertThat((String) updates.get(SupportState.TOOL_RESULT))
                .contains("ya no está vigente", "la conversación ha avanzado", "No es un error",
                        "ofrécele seguir", "vuelva a pedir lo que quería hacer");
    }
}
