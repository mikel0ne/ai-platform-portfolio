package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.Intent;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.domain.OrderStatus;
import io.github.mikel0ne.l1copilot.dto.result.OrderSummary;
import io.github.mikel0ne.l1copilot.service.OrderService;
import io.github.mikel0ne.l1copilot.dto.OrderCardDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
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
        List<OrderSummary> all = orderService.getRecentOrders(state.userId());
        List<OrderSummary> recent = state.intent() == Intent.CANCEL
                ? all.stream().filter(ResolveOrderNode::isCancellable).toList()
                : all;
        List<String> candidates = recent.stream()
                .map(OrderCandidates::describe)
                .toList();
        List<OrderCardDto> orderCards = recent.stream()
                .map(o -> new OrderCardDto(o.id(), o.description(), o.status(), o.imageUrl()))
                .toList();

        if (recent.isEmpty() && !all.isEmpty()) {
            return Map.of(
                    SupportState.TOOL_RESULT, "Hecho: el cliente no tiene pedidos que se puedan cancelar "
                            + "(solo se cancelan los pedidos recién creados o pagados, y ninguno de los suyos lo está). "
                            + "Díselo sin inventar datos y ofrécete a consultar el estado de sus pedidos.",
                    SupportState.AWAITING, Awaiting.NOTHING.name());
        }

        if (recent.isEmpty()) {
            return Map.of(
                    SupportState.TOOL_RESULT, "El usuario no tiene ningún pedido registrado.",
                    SupportState.AWAITING, Awaiting.NOTHING.name());
        }

        if (recent.size() == 1) {
            log.debug("---RESOLVE ORDER--- single candidate: {}", recent.get(0).id());
            return Map.of(
                    SupportState.ORDER_ID, recent.get(0).id(),
                    SupportState.CANDIDATES, candidates,
                    SupportState.ORDER_CARDS, orderCards,
                    SupportState.AWAITING, Awaiting.NOTHING.name());
        }

        String listing = String.join("; ", candidates);
        log.debug("---RESOLVE ORDER--- {} candidates, asking the user to choose", recent.size());
        return Map.of(
                SupportState.CANDIDATES, candidates,
                SupportState.ORDER_CARDS, orderCards,
                SupportState.AWAITING, Awaiting.ORDER_CHOICE.name(),
                SupportState.TOOL_RESULT, String.format(
                        "El usuario tiene varios pedidos recientes: %s. Hay que preguntarle a cuál de "
                        + "ellos se refiere la gestión en curso (sobre cuál quiere actuar, o cuál es "
                        + "el del problema si está reportando una incidencia).", listing));
    }

    private static boolean isCancellable(OrderSummary order) {
        try {
            return OrderStatus.valueOf(order.status()).isCancellable();
        } catch (IllegalArgumentException | NullPointerException e) {
            return false;
        }
    }
}
