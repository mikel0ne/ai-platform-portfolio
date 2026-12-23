package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

// An explicit action that does not match the pending step (forged, repeated or stale) changes nothing in the conversation.
@Component
@Slf4j
public class StaleActionNode implements NodeAction<SupportState> {

    @Override
    public Map<String, Object> apply(SupportState state) {
        log.debug("---STALE ACTION--- {} #{} does not match awaiting={} order={}",
                state.action().orElse(null), state.actionOrderId(), state.awaiting(), state.orderId().orElse(null));

        Map<String, Object> updates = new HashMap<>();
        updates.put(SupportState.TOOL_RESULT, "Hecho: la opción que el cliente ha pulsado ya no está vigente, porque la "
                + "conversación ha avanzado desde que se le mostró, y no se ha ejecutado nada. No es un error ni una "
                + "falta del cliente: explícaselo con naturalidad, sin disculpas ni lenguaje de fallo, y ofrécele seguir "
                + "(que vuelva a pedir lo que quería hacer). " + pending(state));
        state.orderId().ifPresent(orderId -> {
            if (state.awaiting() == Awaiting.CANCEL_CONFIRM) {
                updates.put(SupportState.PENDING_CANCEL_ID, orderId);
            } else if (state.awaiting() == Awaiting.RETURN_CONFIRM) {
                updates.put(SupportState.PENDING_RETURN_ID, orderId);
            }
        });
        return updates;
    }

    private static String pending(SupportState state) {
        String ofOrder = state.orderId().map(id -> " del pedido #" + id).orElse("");
        return switch (state.awaiting()) {
            case CANCEL_CONFIRM -> "Sigue pendiente la confirmación de la cancelación" + ofOrder + ".";
            case RETURN_CONFIRM -> "Sigue pendiente la confirmación de la devolución" + ofOrder + ".";
            case ORDER_CHOICE -> "Sigue pendiente que el cliente elija uno de los pedidos de la lista.";
            default -> "No hay ninguna gestión pendiente; ofrece ayuda con pedidos, devoluciones o incidencias.";
        };
    }
}
