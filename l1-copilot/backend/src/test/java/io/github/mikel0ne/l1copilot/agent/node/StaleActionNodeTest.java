package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.service.OrderService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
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
