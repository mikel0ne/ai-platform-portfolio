package io.github.mikel0ne.l1copilot.agent;

import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudge;
import io.github.mikel0ne.l1copilot.dto.OrderCardDto;
import io.github.mikel0ne.l1copilot.dto.ReturnCardDto;
import io.github.mikel0ne.l1copilot.dto.TicketCardDto;
import io.github.mikel0ne.l1copilot.dto.TicketPreviewDto;
import org.bsc.langgraph4j.state.AgentState;
import org.bsc.langgraph4j.state.Channel;
import org.bsc.langgraph4j.state.Channels;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

public class SupportState extends AgentState {

    public static final String USER_ID = "userId";
    public static final String USER_MESSAGE = "userMessage";
    public static final String TREATMENT = "treatment";
    public static final String HISTORY = "history";
    public static final String INTENT = "intent";
    public static final String SUSPENDED_INTENT = "suspendedIntent";
    public static final String OFFERED_INTENT = "offeredIntent";
    public static final String OFFERED_ORDER_ID = "offeredOrderId";
    public static final String ORDER_ID = "orderId";
    public static final String CANDIDATES = "candidates";
    public static final String PROPOSED_ORDER_ID = "proposedOrderId";
    public static final String AWAITING = "awaiting";
    public static final String CANCELLABLE = "cancellable";
    public static final String RETURNABLE = "returnable";
    public static final String ORDER_RELATED = "orderRelated";
    public static final String VERDICT = "verdict";
    public static final String TENTATIVE = "tentative";
    public static final String NAVIGATING = "navigating";
    public static final String CLARIFY_ATTEMPTS = "clarifyAttempts";
    public static final String PENDING_CANCEL_ID = "pendingCancelId";
    public static final String PENDING_RETURN_ID = "pendingReturnId";
    public static final String CONFIRMATION = "confirmation";
    public static final String TICKET_DRAFT = "ticketDraft";
    public static final String TICKET_PREVIEW = "ticketPreview";
    public static final String TICKET_PREVIEW_ID = "ticketPreviewId";
    public static final String PENDING_TICKET = "pendingTicket";
    public static final String SUPPORT_REQUEST = "supportRequest";
    public static final String CHOICE_FOR = "choiceFor";
    public static final String TICKET_DRAFT_KEY = "ticketDraftKey";
    public static final String TOOL_RESULT = "toolResult";
    public static final String RECEIPT = "receipt";
    public static final String LAST_EXECUTED = "lastExecuted";
    public static final String MISSING_ORDER_ID = "missingOrderId";
    public static final String REPLY = "reply";
    public static final String RESOLVED = "resolved";
    public static final String ORDER_CARDS = "orderCards";
    public static final String TICKET_CARDS = "ticketCards";
    public static final String RETURN_CARDS = "returnCards";
    public static final String BLOCKED = "blocked";
    public static final String SAFETY_SCORE = "safetyScore";
    public static final String SAFETY_OUTCOME = "safetyOutcome";
    public static final String BLOCK_FINAL = "blockFinal";
    public static final String BLOCKED_STREAK = "blockedStreak";
    public static final String UNJUDGED = "unjudged";
    public static final String ACTION = "action";
    public static final String ACTION_TARGET_ID = "actionTargetId";
    public static final String ACTION_ACCEPTED = "actionAccepted";

    static final double NO_SAFETY_SCORE = -1.0;

    // Compacting in batches instead of trimming every turn; older turns are never read by the prompts.
    static final int COMPACT_ABOVE_TURNS = 20;
    public static final int RETAINED_TURNS = 10;

    // Only simple serializable values: the checkpointer persists the state between HTTP turns.
    public static final Map<String, Channel<?>> SCHEMA = Map.of(
            HISTORY, Channels.<List<Turn>>base(SupportState::appendCapped, ArrayList::new)
    );

    // Per-turn values: every turn starts from these, so nothing of the previous turn leaks into the next one.
    public static final Map<String, Object> TURN_RESETS = Map.ofEntries(
            Map.entry(CONFIRMATION, Confirmation.NONE.name()),
            Map.entry(VERDICT, Verdict.NONE.name()),
            Map.entry(TENTATIVE, false),
            Map.entry(NAVIGATING, false),
            Map.entry(PROPOSED_ORDER_ID, 0L),
            Map.entry(TOOL_RESULT, ""),
            Map.entry(RECEIPT, ""),
            Map.entry(MISSING_ORDER_ID, 0L),
            Map.entry(REPLY, ""),
            Map.entry(RESOLVED, false),
            Map.entry(ORDER_CARDS, List.of()),
            Map.entry(TICKET_CARDS, List.of()),
            Map.entry(RETURN_CARDS, List.of()),
            Map.entry(PENDING_CANCEL_ID, 0L),
            Map.entry(PENDING_RETURN_ID, 0L),
            Map.entry(PENDING_TICKET, false),
            Map.entry(CHOICE_FOR, ""),
            Map.entry(BLOCKED, false),
            Map.entry(BLOCK_FINAL, false),
            Map.entry(UNJUDGED, false),
            Map.entry(ACTION, ""),
            Map.entry(ACTION_TARGET_ID, 0L),
            Map.entry(ACTION_ACCEPTED, false),
            Map.entry(SAFETY_SCORE, NO_SAFETY_SCORE),
            Map.entry(SAFETY_OUTCOME, SafetyJudge.Verdict.Outcome.SKIPPED.name()));

    static List<Turn> appendCapped(List<Turn> stored, List<Turn> added) {
        List<Turn> all = new ArrayList<>(stored == null ? List.of() : stored);
        for (Turn turn : added == null ? List.<Turn>of() : added) {
            if (turn.role() == Turn.Role.RETRACT_LAST_USER) {
                retractLastUserTurn(all);
            } else {
                all.add(turn);
            }
        }
        return all.size() <= COMPACT_ABOVE_TURNS
                ? all
                : new ArrayList<>(all.subList(all.size() - RETAINED_TURNS, all.size()));
    }

    private static void retractLastUserTurn(List<Turn> turns) {
        for (int i = turns.size() - 1; i >= 0; i--) {
            if (turns.get(i).role() == Turn.Role.USER) {
                turns.set(i, Turn.user(Turn.BLOCKED_TEXT));
                return;
            }
        }
    }

    public SupportState(Map<String, Object> initData) {
        super(initData);
    }

    public String userId() {
        return this.<String>value(USER_ID)
                .orElseThrow(() -> new IllegalStateException("userId missing from the graph state"));
    }

    public String userMessage() {
        return this.value(USER_MESSAGE, "");
    }

    public Treatment treatment() {
        return Treatment.fromState(this.value(TREATMENT, Treatment.TU.name()));
    }

    public List<Turn> history() {
        return this.value(HISTORY, List::of);
    }

    public Intent intent() {
        return Intent.fromLlm(this.value(INTENT, Intent.NONE.name()));
    }

    public Optional<Intent> suspendedIntent() {
        return this.<String>value(SUSPENDED_INTENT).map(Intent::fromLlm);
    }

    public Optional<Intent> offeredIntent() {
        return this.<String>value(OFFERED_INTENT).map(Intent::fromLlm).filter(i -> i != Intent.NONE);
    }

    public Optional<String> receipt() {
        return this.<String>value(RECEIPT).filter(text -> !text.isBlank());
    }

    public Optional<ExecutedAction> lastExecuted() {
        return this.value(LAST_EXECUTED);
    }

    public Optional<String> ticketDraftKey() {
        return this.value(TICKET_DRAFT_KEY);
    }

    public Optional<Long> offeredOrderId() {
        return this.<Number>value(OFFERED_ORDER_ID).map(Number::longValue).filter(id -> id > 0);
    }

    public Optional<Long> orderId() {
        return this.<Number>value(ORDER_ID).map(Number::longValue);
    }

    public List<String> candidates() {
        return this.value(CANDIDATES, List::of);
    }

    public Optional<Long> proposedOrderId() {
        return this.<Number>value(PROPOSED_ORDER_ID)
                .map(Number::longValue)
                .filter(id -> id > 0);
    }

    public Awaiting awaiting() {
        return Awaiting.fromState(this.value(AWAITING, Awaiting.NOTHING.name()));
    }

    public boolean cancellable() {
        return this.value(CANCELLABLE, false);
    }

    public boolean returnable() {
        return this.value(RETURNABLE, false);
    }

    public boolean orderRelated() {
        return this.value(ORDER_RELATED, false);
    }

    public Verdict verdict() {
        return Verdict.fromLlm(this.value(VERDICT, Verdict.NONE.name()));
    }

    public boolean tentative() {
        return this.value(TENTATIVE, false);
    }

    public boolean navigating() {
        return this.value(NAVIGATING, false);
    }

    public int clarifyAttempts() {
        return this.<Number>value(CLARIFY_ATTEMPTS).map(Number::intValue).orElse(0);
    }

    public Optional<Long> pendingCancelId() {
        return this.<Number>value(PENDING_CANCEL_ID)
                .map(Number::longValue)
                .filter(id -> id > 0);
    }

    public Optional<Long> pendingReturnId() {
        return this.<Number>value(PENDING_RETURN_ID)
                .map(Number::longValue)
                .filter(id -> id > 0);
    }

    public Confirmation confirmation() {
        return Confirmation.fromState(this.value(CONFIRMATION, Confirmation.NONE.name()));
    }

    public String ticketDraft() {
        return this.value(TICKET_DRAFT, "");
    }

    public Optional<TicketPreviewDto> ticketPreview() {
        return this.value(TICKET_PREVIEW);
    }

    public long ticketPreviewId() {
        return this.<Number>value(TICKET_PREVIEW_ID).map(Number::longValue).orElse(0L);
    }

    public boolean pendingTicket() {
        return this.value(PENDING_TICKET, false);
    }

    public Optional<String> supportRequest() {
        return this.value(SUPPORT_REQUEST);
    }

    /** The request the customer was choosing an order for when this turn started. */
    public Optional<Intent> choiceFor() {
        return this.<String>value(CHOICE_FOR).map(Intent::fromLlm).filter(i -> i != Intent.NONE);
    }

    public String toolResult() {
        return this.value(TOOL_RESULT, "");
    }

    public Optional<Long> missingOrderId() {
        return this.<Number>value(MISSING_ORDER_ID)
                .map(Number::longValue)
                .filter(id -> id > 0);
    }

    public String reply() {
        return this.value(REPLY, "");
    }

    public boolean resolved() {
        return this.value(RESOLVED, false);
    }

    public Optional<UiAction> action() {
        return UiAction.fromState(this.value(ACTION, ""));
    }

    public long actionTargetId() {
        return this.<Number>value(ACTION_TARGET_ID).map(Number::longValue).orElse(0L);
    }

    public boolean actionAccepted() {
        return this.value(ACTION_ACCEPTED, false);
    }

    public boolean blocked() {
        return this.value(BLOCKED, false);
    }

    public boolean blockFinal() {
        return this.value(BLOCK_FINAL, false);
    }

    public boolean unjudged() {
        return this.value(UNJUDGED, false);
    }

    public int blockedStreak() {
        return this.<Number>value(BLOCKED_STREAK).map(Number::intValue).orElse(0);
    }

    public Optional<Double> safetyScore() {
        return this.<Number>value(SAFETY_SCORE)
                .map(Number::doubleValue)
                .filter(score -> score >= 0);
    }

    /** What the safety judge did with this turn, in lower case: a turn it never saw is "skipped". */
    public String safetyOutcome() {
        return this.value(SAFETY_OUTCOME, SafetyJudge.Verdict.Outcome.SKIPPED.name()).toLowerCase(Locale.ROOT);
    }

    public List<OrderCardDto> orderCards() {
        return this.value(ORDER_CARDS, List::of);
    }

    public List<TicketCardDto> ticketCards() {
        return this.value(TICKET_CARDS, List::of);
    }

    public List<ReturnCardDto> returnCards() {
        return this.value(RETURN_CARDS, List::of);
    }
}
