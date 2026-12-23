package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.Confirmation;
import io.github.mikel0ne.l1copilot.agent.Intent;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.UiAction;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.state.AgentState;

import java.util.Map;
import java.util.Set;

// Explicit actions are decided here from the structured fields and the stored state alone: no router model, no judge, no verifier.
@Slf4j
final class RouterActions {

    private static final Set<Intent> ORDER_INTENTS =
            Set.of(Intent.TRACKING, Intent.CANCEL, Intent.RETURN, Intent.SUPPORT);

    private RouterActions() {
    }

    // An action that does not match the pending step comes back as an empty update, which the graph routes to stale_action.
    static Map<String, Object> resolve(UiAction action, SupportState state) {
        long orderId = state.actionOrderId();
        Map<String, Object> accepted = switch (action) {
            case PICK_ORDER -> pick(state, orderId);
            case CONFIRM_CANCEL -> answer(state, Intent.CANCEL, Awaiting.CANCEL_CONFIRM, orderId, Confirmation.YES);
            case ABORT_CANCEL -> answer(state, Intent.CANCEL, Awaiting.CANCEL_CONFIRM, orderId, Confirmation.NO);
            case CONFIRM_RETURN -> answer(state, Intent.RETURN, Awaiting.RETURN_CONFIRM, orderId, Confirmation.YES);
            case ABORT_RETURN -> answer(state, Intent.RETURN, Awaiting.RETURN_CONFIRM, orderId, Confirmation.NO);
        };
        log.debug("---ROUTER--- explicit action {} #{} awaiting={} -> {}",
                action, orderId, state.awaiting(), accepted.isEmpty() ? "rejected" : "accepted");
        return accepted;
    }

    // Only an order the user was offered can be picked; those come from the database filtered by user.
    private static Map<String, Object> pick(SupportState state, long orderId) {
        Intent request = state.suspendedIntent().orElse(state.intent());
        if (state.awaiting() != Awaiting.ORDER_CHOICE
                || !ORDER_INTENTS.contains(request)
                || !OrderCandidates.lists(state.candidates(), orderId)) {
            return Map.of();
        }
        return Map.of(
                SupportState.INTENT, request.name(),
                SupportState.ORDER_ID, orderId,
                SupportState.AWAITING, Awaiting.NOTHING.name(),
                SupportState.SUSPENDED_INTENT, AgentState.MARK_FOR_REMOVAL,
                SupportState.CLARIFY_ATTEMPTS, 0,
                SupportState.ACTION_ACCEPTED, true);
    }

    // The answer counts only for the confirmation the card was shown for: same action, same order.
    private static Map<String, Object> answer(SupportState state, Intent intent, Awaiting pending, long orderId,
                                              Confirmation confirmation) {
        if (state.awaiting() != pending || state.orderId().filter(id -> id == orderId).isEmpty()) {
            return Map.of();
        }
        return Map.of(
                SupportState.INTENT, intent.name(),
                SupportState.ORDER_ID, orderId,
                SupportState.CONFIRMATION, confirmation.name(),
                SupportState.CLARIFY_ATTEMPTS, 0,
                SupportState.ACTION_ACCEPTED, true);
    }
}
