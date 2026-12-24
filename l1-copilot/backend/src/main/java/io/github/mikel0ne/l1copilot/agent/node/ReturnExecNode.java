package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.Confirmation;
import io.github.mikel0ne.l1copilot.agent.ExecutedAction;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.UiAction;
import io.github.mikel0ne.l1copilot.dto.ReturnCardDto;
import io.github.mikel0ne.l1copilot.dto.result.ReturnResult;
import io.github.mikel0ne.l1copilot.service.OrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.bsc.langgraph4j.state.AgentState;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
@RequiredArgsConstructor
@Slf4j
public class ReturnExecNode implements NodeAction<SupportState> {

    private final OrderService orderService;

    @Override
    public Map<String, Object> apply(SupportState state) {
        Long orderId = state.orderId()
                .orElseThrow(() -> new IllegalStateException("return_exec without a resolved orderId"));
        log.debug("---RETURN EXEC--- orderId={}", orderId);

        ReturnResult result = orderService.requestReturn(orderId, state.userId());

        Map<String, Object> updates = new HashMap<>();
        updates.put(SupportState.CONFIRMATION, Confirmation.NONE.name());
        updates.put(SupportState.AWAITING, Awaiting.NOTHING.name());

        if (!result.returned()) {
            updates.put(SupportState.TOOL_RESULT, result.reason());
            updates.put(SupportState.RECEIPT, Receipts.returnRefused(orderId, result.status(), state.treatment()));
            updates.put(SupportState.RETURN_CARDS, orderService.findReturnCard(orderId, state.userId()).stream().toList());
            updates.put(SupportState.RESOLVED, false);
            return updates;
        }

        String code = result.reference();
        updates.put(SupportState.TOOL_RESULT, String.format(
                "Devolución %s iniciada para el pedido #%d. Hay que informar al cliente de que su "
                + "devolución ya se ha iniciado y que, justo debajo, la interfaz muestra un enlace a "
                + "la etiqueta de devolución que puede abrir para imprimirla y entregar el paquete al "
                + "transportista. No inventes plazos ni datos.", code, orderId));
        String receipt = Receipts.returnStarted(code, orderId, state.treatment());
        List<ReturnCardDto> cards = orderService.findReturnCard(orderId, state.userId()).stream().toList();
        updates.put(SupportState.RECEIPT, receipt);
        updates.put(SupportState.RETURN_CARDS, cards);
        updates.put(SupportState.LAST_EXECUTED,
                new ExecutedAction(UiAction.CONFIRM_RETURN, orderId, receipt, List.of(), cards));
        updates.put(SupportState.RESOLVED, true);

        updates.put(SupportState.ORDER_ID, AgentState.MARK_FOR_REMOVAL);
        updates.put(SupportState.CANDIDATES, AgentState.MARK_FOR_REMOVAL);
        return updates;
    }
}
