package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.dto.OrderCardDto;
import io.github.mikel0ne.l1copilot.dto.result.OrderSummary;
import io.github.mikel0ne.l1copilot.service.OrderService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ResolveOrderNodeTest {

    private final OrderService orderService = mock(OrderService.class);
    private final ResolveOrderNode node = new ResolveOrderNode(orderService);

    private static OrderSummary order(long id, String status) {
        return new OrderSummary(id, "Pedido " + id, status, LocalDate.of(2026, 1, 1), null);
    }

    private Map<String, Object> run(String intent, OrderSummary... orders) {
        when(orderService.getRecentOrders("u1")).thenReturn(List.of(orders));
        Map<String, Object> data = new HashMap<>();
        data.put(SupportState.USER_ID, "u1");
        data.put(SupportState.INTENT, intent);
        return node.apply(new SupportState(data));
    }

    @SuppressWarnings("unchecked")
    private static List<Long> cardIds(Map<String, Object> updates) {
        return ((List<OrderCardDto>) updates.get(SupportState.ORDER_CARDS)).stream().map(OrderCardDto::id).toList();
    }

    @Test
    @DisplayName("Cancel: only CREATED and PAID orders are offered, in the list and in the cards")
    void cancelOffersOnlyCancellableOrders() {
        Map<String, Object> updates = run("CANCEL", order(1, "CREATED"), order(2, "SHIPPED"), order(3, "PAID"),
                order(4, "DELIVERED"), order(5, "CANCELLED"));

        assertThat(cardIds(updates)).containsExactly(1L, 3L);
        assertThat(updates).containsEntry(SupportState.AWAITING, "ORDER_CHOICE");
        assertThat((List<String>) updates.get(SupportState.CANDIDATES)).hasSize(2).allMatch(c -> !c.contains("#2 "));
    }

    @Test
    @DisplayName("Cancel with a single cancellable order resolves it without asking")
    void cancelWithOneCancellableOrderResolvesIt() {
        Map<String, Object> updates = run("CANCEL", order(1, "DELIVERED"), order(2, "PAID"));

        assertThat(updates).containsEntry(SupportState.ORDER_ID, 2L).containsEntry(SupportState.AWAITING, "NOTHING");
    }

    @Test
    @DisplayName("Cancel without any cancellable order: a clear fact for the Responder and nothing pending")
    void cancelWithoutCancellableOrdersSaysSo() {
        Map<String, Object> updates = run("CANCEL", order(1, "DELIVERED"), order(2, "SHIPPED"));

        assertThat((String) updates.get(SupportState.TOOL_RESULT)).startsWith("Hecho: el cliente no tiene pedidos que se puedan cancelar");
        assertThat(updates).containsEntry(SupportState.AWAITING, "NOTHING")
                .doesNotContainKeys(SupportState.ORDER_ID, SupportState.CANDIDATES, SupportState.ORDER_CARDS);
    }

    @Test
    @DisplayName("Other intents keep offering every order")
    void otherIntentsOfferEveryOrder() {
        Map<String, Object> updates = run("TRACKING", order(1, "DELIVERED"), order(2, "SHIPPED"));

        assertThat(cardIds(updates)).containsExactly(1L, 2L);
        assertThat(updates).containsEntry(SupportState.AWAITING, "ORDER_CHOICE");
    }

    @Test
    @DisplayName("A customer without orders still gets the no-orders message")
    void noOrdersAtAll() {
        Map<String, Object> updates = run("CANCEL");

        assertThat((String) updates.get(SupportState.TOOL_RESULT)).contains("ningún pedido registrado");
    }
}
