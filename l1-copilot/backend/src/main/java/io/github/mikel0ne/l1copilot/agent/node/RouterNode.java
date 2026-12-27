package io.github.mikel0ne.l1copilot.agent.node;

import dev.langchain4j.service.output.OutputParsingException;
import io.github.mikel0ne.l1copilot.agent.AssentGuard;
import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.Confirmation;
import io.github.mikel0ne.l1copilot.agent.Intent;
import io.github.mikel0ne.l1copilot.agent.Navigation;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.Turn;
import io.github.mikel0ne.l1copilot.agent.UiAction;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier;
import io.github.mikel0ne.l1copilot.agent.llm.PromptData;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudge;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudgeProperties.Mode;
import io.github.mikel0ne.l1copilot.config.ConversationHistoryProperties;
import io.github.mikel0ne.l1copilot.service.OrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.bsc.langgraph4j.state.AgentState;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

@Component
@RequiredArgsConstructor
@Slf4j
public class RouterNode implements NodeAction<SupportState> {

    private static final Pattern NUMBER = Pattern.compile("\\d+");

    private final IntentClassifier classifier;
    private final ConversationHistoryProperties history;
    private final SafetyJudge safetyJudge;
    private final OrderService orderService;

    @Override
    public Map<String, Object> apply(SupportState state) {
        Map<String, Object> updates = new HashMap<>(route(state));
        if (Boolean.TRUE.equals(updates.get(SupportState.BLOCKED))
                || Boolean.TRUE.equals(updates.get(SupportState.UNJUDGED))) {
            return updates;
        }
        if (state.blockedStreak() > 0) {
            updates.put(SupportState.BLOCKED_STREAK, 0);
        }
        if (state.awaiting() == Awaiting.ORDER_CHOICE) {
            updates.put(SupportState.CHOICE_FOR, state.suspendedIntent().orElse(state.intent()).name());
        }
        boolean offerAccepted = !Boolean.TRUE.equals(updates.get(SupportState.NAVIGATING)) && state.offeredIntent()
                .filter(offered -> offered.name().equals(updates.get(SupportState.INTENT)))
                .isPresent();
        if (offerAccepted) {
            focusAcceptedOrder(state, updates);
        } else if (state.offeredIntent().isPresent()) {
            updates.put(SupportState.OFFERED_INTENT, Intent.NONE.name());
        }
        if (state.offeredOrderId().isPresent()) {
            updates.put(SupportState.OFFERED_ORDER_ID, 0L);
        }
        return updates;
    }

    // An accepted offer skips the verifier, the node that would otherwise turn the proposed order into the focus.
    private static void focusAcceptedOrder(SupportState state, Map<String, Object> updates) {
        Object named = updates.get(SupportState.PROPOSED_ORDER_ID);
        Object order = named != null ? named : state.offeredOrderId().orElse(null);
        if (order != null) {
            updates.put(SupportState.ORDER_ID, order);
            updates.put(SupportState.CANDIDATES, AgentState.MARK_FOR_REMOVAL);
        }
    }

    private Map<String, Object> route(SupportState state) {
        log.debug("---ROUTER--- awaiting={} intent={} suspended={}",
                state.awaiting(), state.intent(), state.suspendedIntent().orElse(null));

        // Card and button clicks are resolved in code from structured fields; no text is read, so there is nothing to judge.
        Optional<UiAction> action = state.action();
        if (action.isPresent()) {
            return RouterActions.resolve(action.get(), state);
        }

        // A bare assent carries no text that could impersonate anyone, and AssentGuard already resolves it.
        String message = state.userMessage();
        SafetyJudge.Check safety = AssentGuard.isBareAssent(message) ? safetyJudge.skip() : safetyJudge.submit(message);

        // During a digression the suspended request is the current one, so resuming it keeps its intent.
        Intent effectiveCurrent = state.suspendedIntent().orElse(state.intent());

        IntentClassifier.RouterDecision raw = classify(state, effectiveCurrent);
        IntentClassifier.RouterDecision decision =
                AssentGuard.apply(raw, state.awaiting(), state.offeredIntent(), state.userMessage());
        if (!decision.equals(raw)) {
            log.debug("---ROUTER--- bare assent with nothing awaited: {} -> {} (offered={})",
                    raw.intent(), decision.intent(), state.offeredIntent().orElse(null));
        }

        SafetyJudge.Verdict verdict = safety.await();
        // Fail closed: otherwise exhausting the judge's quota would switch it off
        if (safetyJudge.mode() == Mode.ENFORCE && verdict.outcome() == SafetyJudge.Verdict.Outcome.FAILED) {
            Map<String, Object> unjudged = new HashMap<>(Map.of(SupportState.UNJUDGED, true,
                    SupportState.SAFETY_OUTCOME, verdict.outcome().name(), SupportState.HISTORY, List.of(Turn.retractLastUser())));
            PendingStep.showAgain(state, orderService, unjudged);
            return unjudged;
        }
        Map<String, Object> updates = new HashMap<>(verdict.blocks() ? block(state, decision) : decide(state, decision));
        updates.put(SupportState.SAFETY_OUTCOME, verdict.outcome().name());
        verdict.score().ifPresent(score -> updates.put(SupportState.SAFETY_SCORE, score));
        return updates;
    }

    // A blocked turn leaves the conversation exactly where it was: the decision is dropped, not applied.
    private Map<String, Object> block(SupportState state, IntentClassifier.RouterDecision ignored) {
        int streak = state.blockedStreak() + 1;
        log.debug("---ROUTER--- safety judge blocked the turn ({} in a row), decision ignored: {}",
                streak, ignored.intent());
        return Map.of(
                SupportState.BLOCKED, true,
                SupportState.BLOCKED_STREAK, streak,
                SupportState.HISTORY, List.of(Turn.retractLastUser()));
    }

    private Map<String, Object> decide(SupportState state, IntentClassifier.RouterDecision decision) {
        Optional<Map<String, Object>> navigation = RouterNavigation.resolve(
                Navigation.fromLlm(decision.navigation()), Intent.fromLlm(decision.intent()), state);
        if (navigation.isPresent()) {
            return navigation.get();
        }

        RouterTurn turn = new RouterTurn(state, decision);
        if (RouterPolicies.suspendForDigression(turn)) {
            return turn.updates();
        }

        // Draft drop goes before focus because routesToVerify reads the effective awaiting and draft; focus
        // goes before confirmation because answersPendingAction reads the order the focus step wrote.
        RouterPolicies.resumeAfterDigression(turn);
        RouterPolicies.recordIntent(turn);
        RouterPolicies.dropTicketDraft(turn);
        RouterPolicies.moveFocus(turn);
        RouterPolicies.bindConfirmation(turn);
        RouterPolicies.countClarifyAttempts(turn);

        log.debug("---ROUTER--- decision: intent={} orderId={} confirmation={}",
                decision.intent(), decision.orderId(), decision.confirmation());
        return turn.updates();
    }

    // An unparseable decision degrades to OTHER, which asks for clarification and executes nothing.
    private IntentClassifier.RouterDecision classify(SupportState state, Intent effectiveCurrent) {
        String candidates = describeCandidates(state);
        String focus = describeFocus(state);
        String transcript = IntentClassifier.fenceSafe(history.classifier().render(state.history()));
        try {
            return grounded(classifier.classify(state.userMessage(), effectiveCurrent.name(),
                    state.awaiting().asSeenByRouter().name(), candidates, focus, transcript),
                    state.userMessage(), candidates, focus, transcript);
        } catch (OutputParsingException e) {
            log.warn("Router output not parseable, degrading to OTHER: {}", e.getMessage());
            return new IntentClassifier.RouterDecision(Intent.OTHER.name(), null, Confirmation.NONE.name(),
                    Navigation.NONE.name());
        }
    }

    // A model can fill the order id with a number nobody mentioned, and that would move the focus to it.
    private static IntentClassifier.RouterDecision grounded(IntentClassifier.RouterDecision decision, String... shown) {
        Long orderId = decision.orderId();
        if (orderId == null || Arrays.stream(shown).anyMatch(text -> NUMBER.matcher(text).results()
                .anyMatch(number -> number.group().equals(orderId.toString())))) {
            return decision;
        }
        log.debug("---ROUTER--- orderId={} dropped: it is nowhere in the conversation", orderId);
        return new IntentClassifier.RouterDecision(decision.intent(), null, decision.confirmation(),
                decision.navigation(), decision.orderRelated());
    }

    // The router names an order only if it can see it: without the list, "mejor devuélveme el monitor" over a pending card
    // came back with the order of the card. An order choice keeps the list the customer is choosing from.
    private String describeCandidates(SupportState state) {
        List<String> candidates = state.awaiting() == Awaiting.ORDER_CHOICE
                ? state.candidates()
                : orderService.getRecentOrders(state.userId()).stream().map(OrderCandidates::describe).toList();
        if (candidates.isEmpty()) {
            return "(ninguno)";
        }
        return PromptData.strings(candidates);
    }

    private String describeFocus(SupportState state) {
        return state.orderId().map(id -> "#" + id).orElse("(ninguno)");
    }
}
