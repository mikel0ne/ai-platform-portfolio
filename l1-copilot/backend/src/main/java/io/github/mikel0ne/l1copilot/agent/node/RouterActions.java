package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.Confirmation;
import io.github.mikel0ne.l1copilot.agent.Intent;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.UiAction;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.state.AgentState;

import java.util.Map;

// Explicit actions are decided here from the structured fields and the stored state alone: no router model, no judge, no verifier.
@Slf4j
final class RouterActions {

    private RouterActions() {
    }

    // An action that does not match the pending step comes back as an empty update, which the graph routes to stale_action.
    static Map<String, Object> resolve(UiAction action, SupportState state) {
        long targetId = state.actionTargetId();
        Map<String, Object> accepted = switch (action) {
            case PICK_ORDER -> pick(state, targetId);
            case CONFIRM_CANCEL -> answer(state, Intent.CANCEL, Awaiting.CANCEL_CONFIRM, targetId, Confirmation.YES);
            case ABORT_CANCEL -> answer(state, Intent.CANCEL, Awaiting.CANCEL_CONFIRM, targetId, Confirmation.NO);
            case CONFIRM_RETURN -> answer(state, Intent.RETURN, Awaiting.RETURN_CONFIRM, targetId, Confirmation.YES);
            case ABORT_RETURN -> answer(state, Intent.RETURN, Awaiting.RETURN_CONFIRM, targetId, Confirmation.NO);
            case CONFIRM_TICKET -> answerTicket(state, targetId, Confirmation.YES);
            case ABORT_TICKET -> answerTicket(state, targetId, Confirmation.NO);
        };
        log.debug("---ROUTER--- explicit action {} #{} awaiting={} -> {}",
                action, targetId, state.awaiting(), accepted.isEmpty() ? "rejected" : "accepted");
        return accepted;
    }

    // Only an order the user was offered can be picked; those come from the database filtered by user.
    private static Map<String, Object> pick(SupportState state, long orderId) {
        Intent request = state.suspendedIntent().orElse(state.intent());
        if (state.awaiting() != Awaiting.ORDER_CHOICE
                || !request.targetsOrder()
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

    // Each draft has its own id, so a button over an older version of the text never creates the current one.
    private static Map<String, Object> answerTicket(SupportState state, long draftId, Confirmation confirmation) {
        if (state.awaiting() != Awaiting.TICKET_CONFIRM || state.ticketPreview().isEmpty()
                || state.ticketPreviewId() != draftId) {
            return Map.of();
        }
        return Map.of(
                SupportState.INTENT, Intent.SUPPORT.name(),
                SupportState.CONFIRMATION, confirmation.name(),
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
                SupportState.SUSPENDED_INTENT, AgentState.MARK_FOR_REMOVAL,
                SupportState.CLARIFY_ATTEMPTS, 0,
                SupportState.ACTION_ACCEPTED, true);
    }
}
