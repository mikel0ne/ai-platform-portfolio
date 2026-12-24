package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.Confirmation;
import io.github.mikel0ne.l1copilot.agent.ExecutedAction;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.UiAction;
import io.github.mikel0ne.l1copilot.dto.result.CancellationResult;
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
public class CancelExecNode implements NodeAction<SupportState> {

    private final OrderService orderService;

    @Override
    public Map<String, Object> apply(SupportState state) {
        Long orderId = state.orderId()
                .orElseThrow(() -> new IllegalStateException("cancel_exec without a resolved orderId"));
        log.debug("---CANCEL EXEC--- orderId={}", orderId);

        CancellationResult result = orderService.cancelOrder(orderId, state.userId());
        String receipt = result.cancelled()
                ? Receipts.cancelled(orderId, state.treatment())
                : Receipts.cancellationRefused(orderId, result.status(), state.treatment());

        Map<String, Object> updates = new HashMap<>();
        updates.put(SupportState.TOOL_RESULT, result.reason());
        updates.put(SupportState.RECEIPT, receipt);
        updates.put(SupportState.RESOLVED, result.cancelled());
        updates.put(SupportState.ORDER_ID, AgentState.MARK_FOR_REMOVAL);
        updates.put(SupportState.CANDIDATES, AgentState.MARK_FOR_REMOVAL);
        updates.put(SupportState.CONFIRMATION, Confirmation.NONE.name());
        updates.put(SupportState.AWAITING, Awaiting.NOTHING.name());
        if (result.cancelled()) {
            updates.put(SupportState.LAST_EXECUTED,
                    new ExecutedAction(UiAction.CONFIRM_CANCEL, orderId, receipt, List.of(), List.of()));
        }
        return updates;
    }
}
