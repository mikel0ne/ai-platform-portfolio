package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.dto.OrderCardDto;
import io.github.mikel0ne.l1copilot.service.OrderService;

import java.util.List;
import java.util.Map;

// Only the last message has live buttons, so a turn that leaves the pending step untouched has to show its card again.
final class PendingStep {

    private PendingStep() {
    }

    // Everything shown comes from the stored state, never from the message, so it is the card already offered.
    static void showAgain(SupportState state, OrderService orders, Map<String, Object> updates) {
        switch (state.awaiting()) {
            case CANCEL_CONFIRM -> state.orderId().ifPresent(id -> updates.put(SupportState.PENDING_CANCEL_ID, id));
            case RETURN_CONFIRM -> state.orderId().ifPresent(id -> updates.put(SupportState.PENDING_RETURN_ID, id));
            case TICKET_CONFIRM -> updates.put(SupportState.PENDING_TICKET, true);
            case ORDER_CHOICE -> updates.put(SupportState.ORDER_CARDS, offeredOrders(state, orders));
            case NOTHING, TICKET_INFO -> {
            }
        }
    }

    private static List<OrderCardDto> offeredOrders(SupportState state, OrderService orders) {
        return orders.getRecentOrders(state.userId()).stream()
                .filter(order -> OrderCandidates.lists(state.candidates(), order.id()))
                .map(OrderCardDto::of)
                .toList();
    }
}
