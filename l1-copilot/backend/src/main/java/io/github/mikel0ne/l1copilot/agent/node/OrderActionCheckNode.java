package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.Confirmation;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.Treatment;
import io.github.mikel0ne.l1copilot.domain.OrderStatus;
import io.github.mikel0ne.l1copilot.service.OrderNotFoundException;
import org.bsc.langgraph4j.action.NodeAction;
import org.bsc.langgraph4j.state.AgentState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;

// The confirmation protocol shared by every action on an order; subclasses only bring the business check and the wording.
abstract class OrderActionCheckNode implements NodeAction<SupportState> {

    private static final Logger log = LoggerFactory.getLogger(OrderActionCheckNode.class);

    private final String allowedKey;
    private final String pendingIdKey;
    private final Awaiting confirmStep;

    OrderActionCheckNode(String allowedKey, String pendingIdKey, Awaiting confirmStep) {
        this.allowedKey = allowedKey;
        this.pendingIdKey = pendingIdKey;
        this.confirmStep = confirmStep;
    }

    /** status is null when the service reports none or one this version does not know. */
    record Eligibility(boolean allowed, OrderStatus status, String description) {

        static Eligibility of(boolean allowed, String rawStatus, String description) {
            for (OrderStatus known : OrderStatus.values()) {
                if (known.name().equals(rawStatus)) {
                    return new Eligibility(allowed, known, description);
                }
            }
            return new Eligibility(allowed, null, description);
        }
    }

    abstract Eligibility check(long orderId, String userId);

    abstract String refusal(long orderId, Eligibility eligibility);

    /** The answer when the order changed between showing the card and confirming it. */
    abstract String refusedReceipt(long orderId, OrderStatus status, Treatment treatment);

    abstract String declined(long orderId);

    abstract String confirmationRequest(Eligibility eligibility);

    void onRefusal(SupportState state, long orderId, Eligibility eligibility, Map<String, Object> updates) {
    }

    @Override
    public final Map<String, Object> apply(SupportState state) {
        long orderId = state.orderId()
                .orElseThrow(() -> new IllegalStateException(confirmStep + " check without a resolved orderId"));
        log.debug("---{} CHECK--- orderId={} confirmation={}", confirmStep, orderId, state.confirmation());

        Map<String, Object> updates = new HashMap<>();
        Eligibility eligibility;
        try {
            eligibility = check(orderId, state.userId());
        } catch (OrderNotFoundException e) {
            updates.put(SupportState.TOOL_RESULT, String.format(
                    "No existe el pedido #%d entre los pedidos del usuario.", orderId));
            updates.put(SupportState.MISSING_ORDER_ID, orderId);
            updates.put(SupportState.ORDER_ID, AgentState.MARK_FOR_REMOVAL);
            updates.put(SupportState.CANDIDATES, AgentState.MARK_FOR_REMOVAL);
            updates.put(allowedKey, false);
            updates.put(SupportState.AWAITING, Awaiting.NOTHING.name());
            return updates;
        }

        updates.put(allowedKey, eligibility.allowed());
        if (!eligibility.allowed()) {
            close(updates, refusal(orderId, eligibility));
            onRefusal(state, orderId, eligibility, updates);
            if (state.confirmation() == Confirmation.YES && eligibility.status() != null) {
                updates.put(SupportState.RECEIPT, refusedReceipt(orderId, eligibility.status(), state.treatment()));
                updates.put(SupportState.RESOLVED, false);
            }
            return updates;
        }
        switch (state.confirmation()) {
            case YES -> updates.put(SupportState.AWAITING, Awaiting.NOTHING.name());
            case NO -> close(updates, declined(orderId));
            default -> {
                updates.put(SupportState.TOOL_RESULT, confirmationRequest(eligibility));
                updates.put(SupportState.AWAITING, confirmStep.name());
                updates.put(pendingIdKey, orderId);
            }
        }
        return updates;
    }

    private static void close(Map<String, Object> updates, String toolResult) {
        updates.put(SupportState.TOOL_RESULT, toolResult);
        updates.put(SupportState.CANDIDATES, AgentState.MARK_FOR_REMOVAL);
        updates.put(SupportState.AWAITING, Awaiting.NOTHING.name());
        updates.put(SupportState.RESOLVED, true);
    }
}
