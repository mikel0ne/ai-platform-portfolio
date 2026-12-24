package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.ExecutedAction;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.service.OrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

// An explicit action that does not match the pending step (forged, repeated or stale) executes nothing; repeating the last
// executed one, as a client retrying after a lost answer does, gets the original receipt.
@Component
@RequiredArgsConstructor
@Slf4j
public class StaleActionNode implements NodeAction<SupportState> {

    private final OrderService orderService;

    @Override
    public Map<String, Object> apply(SupportState state) {
        log.debug("---STALE ACTION--- {} #{} does not match awaiting={} order={}",
                state.action().orElse(null), state.actionTargetId(), state.awaiting(), state.orderId().orElse(null));

        Map<String, Object> updates = new HashMap<>();
        Optional<ExecutedAction> repeated = state.lastExecuted()
                .filter(done -> done.matches(state.action().orElse(null), state.actionTargetId()));
        if (repeated.isPresent()) {
            updates.put(SupportState.RECEIPT, repeated.get().receipt());
            updates.put(SupportState.TICKET_CARDS, repeated.get().tickets());
            updates.put(SupportState.RETURN_CARDS, repeated.get().returns());
            updates.put(SupportState.RESOLVED, true);
            PendingStep.showAgain(state, orderService, updates);
            return updates;
        }
        updates.put(SupportState.TOOL_RESULT, "Hecho: la opción que el cliente ha pulsado ya no está vigente, porque la "
                + "conversación ha avanzado desde que se le mostró, y no se ha ejecutado nada. No es un error ni una "
                + "falta del cliente: explícaselo con naturalidad, sin disculpas ni lenguaje de fallo, y ofrécele seguir "
                + "(que vuelva a pedir lo que quería hacer). " + pending(state));
        PendingStep.showAgain(state, orderService, updates);
        return updates;
    }

    private static String pending(SupportState state) {
        String ofOrder = state.orderId().map(id -> " del pedido #" + id).orElse("");
        return switch (state.awaiting()) {
            case CANCEL_CONFIRM -> "Sigue pendiente la confirmación de la cancelación" + ofOrder + ".";
            case RETURN_CONFIRM -> "Sigue pendiente la confirmación de la devolución" + ofOrder + ".";
            case ORDER_CHOICE -> "Sigue pendiente que el cliente elija uno de los pedidos de la lista.";
            case TICKET_CONFIRM -> "Sigue pendiente que el cliente confirme o descarte el borrador de incidencia mostrado.";
            default -> "No hay ninguna gestión pendiente; ofrece ayuda con pedidos, devoluciones o incidencias.";
        };
    }
}
