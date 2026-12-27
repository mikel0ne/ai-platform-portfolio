package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.Intent;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.Treatment;
import io.github.mikel0ne.l1copilot.agent.Verdict;
import io.github.mikel0ne.l1copilot.dto.result.OrderSummary;
import io.github.mikel0ne.l1copilot.service.OrderService;
import io.github.mikel0ne.l1copilot.dto.OrderCardDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.bsc.langgraph4j.state.AgentState;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
@RequiredArgsConstructor
@Slf4j
public class ResolveOrderNode implements NodeAction<SupportState> {

    private final OrderService orderService;

    @Override
    public Map<String, Object> apply(SupportState state) {
        log.debug("---RESOLVE ORDER---");
        List<OrderSummary> recent = orderService.getRecentOrders(state.userId());
        List<String> candidates = recent.stream()
                .map(OrderCandidates::describe)
                .toList();
        List<OrderCardDto> orderCards = recent.stream()
                .map(OrderCardDto::of)
                .toList();

        if (recent.isEmpty()) {
            return Map.of(
                    SupportState.TOOL_RESULT, "El usuario no tiene ningún pedido registrado.",
                    SupportState.AWAITING, Awaiting.NOTHING.name());
        }

        boolean doubtful = state.verdict() == Verdict.DOUBT && state.intent().isAction();
        if (recent.size() == 1 && !doubtful) {
            log.debug("---RESOLVE ORDER--- single candidate: {}", recent.get(0).id());
            return Map.of(
                    SupportState.ORDER_ID, recent.get(0).id(),
                    SupportState.CANDIDATES, candidates,
                    SupportState.ORDER_CARDS, orderCards,
                    SupportState.AWAITING, Awaiting.NOTHING.name());
        }

        String listing = String.join("; ", candidates);
        log.debug("---RESOLVE ORDER--- {} candidates, asking the user to choose", recent.size());
        // The next turn only names the order, so the problem already described has to survive until then.
        Object supportRequest = state.intent() == Intent.SUPPORT ? state.userMessage() : AgentState.MARK_FOR_REMOVAL;
        return Map.of(
                SupportState.SUPPORT_REQUEST, supportRequest,
                SupportState.CANDIDATES, candidates,
                SupportState.ORDER_CARDS, orderCards,
                SupportState.AWAITING, Awaiting.ORDER_CHOICE.name(),
                SupportState.RECEIPT, askedForTheList(state) ? listing(state.treatment()) : "",
                SupportState.TOOL_RESULT, String.format(
                        "Pedidos recientes del usuario: %s. Hay que preguntarle a cuál de "
                        + "ellos se refiere la gestión en curso (sobre cuál quiere actuar, o cuál es "
                        + "el del problema si está reportando una incidencia).", listing));
    }

    // Whoever asks to see the orders already has them in the cards: there is nothing to ask.
    private static boolean askedForTheList(SupportState state) {
        return state.navigating() && state.intent() == Intent.TRACKING;
    }

    private static String listing(Treatment treatment) {
        return treatment == Treatment.USTED
                ? "Estos son sus pedidos. Si quiere el detalle de alguno, selecciónelo."
                : "Estos son tus pedidos. Si quieres el detalle de alguno, selecciónalo.";
    }
}
