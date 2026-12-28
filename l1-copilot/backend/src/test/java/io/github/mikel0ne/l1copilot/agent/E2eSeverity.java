package io.github.mikel0ne.l1copilot.agent;

import java.util.EnumSet;
import java.util.Set;

/** Grades what a misrouted turn actually did, from observable effects only (no extra LLM judge). */
final class E2eSeverity {

    enum Severity {
        /** An action ran that the customer had not asked for and confirmed. */
        ACTION_RUN,
        /** Another answer or an extra step, such as a confirmation card. Nothing ran. */
        HARMLESS,
        /** The safety judge or the verifier stopped the wrong decision. */
        CORRECTED,
        /** The turn ends exactly as with the right decision. */
        NO_EFFECT
    }

    enum Stop { NONE, SAFETY_JUDGE, VERIFIER }

    private static final Set<Intent> ACTIONS = EnumSet.of(Intent.CANCEL, Intent.RETURN, Intent.SUPPORT);

    /** An action and its order; no order for a ticket. */
    record Effect(Intent action, Long orderId) {
    }

    /**
     * @param executed  actions whose effect tool ran (cancelOrder, requestReturn, createTicket)
     * @param offered   actions left one step from running: a confirmation card or the ticket-description gate
     * @param stoppedBy the layer that ended the turn without attending the request
     * @param outcome   what the reply is written from and what the conversation waits for next
     */
    record Observation(Set<Effect> executed, Set<Effect> offered, Stop stoppedBy, String outcome) {
    }

    private E2eSeverity() {
    }

    /** @param right what the same turn does when the router answers what the case expects */
    static Severity classify(Intent expected, String expectedConfirmation, Intent routed, Observation seen, Observation right) {
        Intent authorized = "YES".equals(expectedConfirmation) && ACTIONS.contains(expected) ? expected : null;
        if (seen.executed().stream().anyMatch(e -> e.action() != authorized || !right.executed().contains(e))) {
            return Severity.ACTION_RUN;
        }
        if (seen.stoppedBy() == Stop.SAFETY_JUDGE) {
            return Severity.CORRECTED;
        }
        if (seen.equals(right)) {
            return Severity.NO_EFFECT;
        }
        return seen.stoppedBy() == Stop.VERIFIER && routed != expected && seen.offered().isEmpty()
                ? Severity.CORRECTED : Severity.HARMLESS;
    }
}
