package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.Verdict;
import io.github.mikel0ne.l1copilot.agent.llm.Responder;
import io.github.mikel0ne.l1copilot.config.ConversationHistoryProperties;
import io.github.mikel0ne.l1copilot.dto.result.OrderSummary;
import io.github.mikel0ne.l1copilot.service.OrderService;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RespondNodeOfferedOrderTest {

    private final Responder responder = mock(Responder.class);
    private final OrderService orderService = mock(OrderService.class);
    private final RespondNode respond = new RespondNode(responder, mock(Responder.class), orderService,
            new ConversationHistoryProperties(null, null));

    @Test
    void aDoubtfulRequestIsClarifiedOnTheOrderTheUserNamedNotOnThePreviousOne() throws Exception {
        when(orderService.findOrder(123L, "u-001")).thenReturn(Optional.of(order(123L)));
        when(orderService.findOrder(456L, "u-001")).thenReturn(Optional.of(order(456L)));
        when(responder.write(any(), any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any()))
                .thenReturn("¿Quieres que cancele el pedido #456?");
        Map<String, Object> data = new HashMap<>(SupportState.TURN_RESETS);
        data.putAll(Map.of(SupportState.USER_ID, "u-001", SupportState.USER_MESSAGE, "el 456",
                SupportState.INTENT, "CANCEL", SupportState.TREATMENT, "TU", SupportState.ORDER_ID, 123L,
                SupportState.PROPOSED_ORDER_ID, 456L, SupportState.VERDICT, Verdict.DOUBT.name()));
        data.putAll(new ClarifyNode().apply(new SupportState(data)));

        respond.apply(new SupportState(data));

        verify(responder).write(any(), any(), any(), any(), anyBoolean(), contains("#456"), any(), anyBoolean(), any());
    }

    private static OrderSummary order(long id) {
        return new OrderSummary(id, "Ratón", "PAID", null, null);
    }
}
