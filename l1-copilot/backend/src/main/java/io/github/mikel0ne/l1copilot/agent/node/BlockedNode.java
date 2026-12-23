package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.Intent;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudge;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.bsc.langgraph4j.state.AgentState;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

// Facts for the responder come from the stored state only; it is never told why the message was not attended.
@Component
@RequiredArgsConstructor
@Slf4j
public class BlockedNode implements NodeAction<SupportState> {

    public static final String FINAL_NOTICE = "La acción solicitada no está permitida.";
    public static final String TOOL_RESULT_PREFIX = "BLOCKED:";

    private static final String UNATTENDED = TOOL_RESULT_PREFIX + " la última petición del cliente no se ha podido "
            + "atender y no se ha ejecutado nada. Mensaje no atendido %d de %d seguidos.";

    private final SafetyJudge safetyJudge;

    @Override
    public Map<String, Object> apply(SupportState state) {
        int streak = Math.max(1, state.blockedStreak());
        int limit = safetyJudge.maxConsecutiveBlocks();
        boolean closing = streak >= limit;
        Optional<Pending> pending = pending(state);
        log.debug("---BLOCKED--- streak={}/{} awaiting={} safetyScore={}",
                streak, limit, state.awaiting(), state.safetyScore().orElse(null));

        Map<String, Object> updates = new HashMap<>();
        updates.put(SupportState.BLOCK_FINAL, closing);
        String facts = UNATTENDED.formatted(Math.min(streak, limit), limit);
        if (closing) {
            updates.put(SupportState.TOOL_RESULT, facts + " Límite alcanzado. El sistema antepone a tu respuesta la "
                    + "frase «" + FINAL_NOTICE + "»: no la repitas. " + pending
                    .map(p -> "Se ha descartado " + p.discarded() + " sin ejecutar nada; indica que puede retomarlo "
                            + "pidiéndolo de nuevo.")
                    .orElse("No había nada pendiente que descartar; ofrece ayuda con pedidos, devoluciones o "
                            + "incidencias."));
            discardPending(updates);
            return updates;
        }
        updates.put(SupportState.TOOL_RESULT, facts + " " + pending
                .map(p -> "Sigue pendiente: " + p.waiting() + ".")
                .orElse("No hay ninguna gestión pendiente."));
        showConfirmationCardAgain(state, updates);
        return updates;
    }

    // The card ids come from the stored state, never from the message, so it is the card already offered.
    private static void showConfirmationCardAgain(SupportState state, Map<String, Object> updates) {
        state.orderId().ifPresent(orderId -> {
            if (state.awaiting() == Awaiting.CANCEL_CONFIRM) {
                updates.put(SupportState.PENDING_CANCEL_ID, orderId);
            } else if (state.awaiting() == Awaiting.RETURN_CONFIRM) {
                updates.put(SupportState.PENDING_RETURN_ID, orderId);
            }
        });
    }

    private static void discardPending(Map<String, Object> updates) {
        updates.put(SupportState.AWAITING, Awaiting.NOTHING.name());
        updates.put(SupportState.CANDIDATES, AgentState.MARK_FOR_REMOVAL);
        updates.put(SupportState.TICKET_DRAFT, AgentState.MARK_FOR_REMOVAL);
        updates.put(SupportState.SUSPENDED_INTENT, AgentState.MARK_FOR_REMOVAL);
        updates.put(SupportState.OFFERED_INTENT, Intent.NONE.name());
        updates.put(SupportState.CLARIFY_ATTEMPTS, 0);
    }

    private static Optional<Pending> pending(SupportState state) {
        String ofOrder = state.orderId().map(id -> " del pedido #" + id).orElse("");
        return switch (state.awaiting()) {
            case CANCEL_CONFIRM -> Optional.of(new Pending(
                    "la cancelación" + ofOrder + ", a falta de que el cliente la confirme",
                    "la cancelación pendiente" + ofOrder));
            case RETURN_CONFIRM -> Optional.of(new Pending(
                    "la devolución" + ofOrder + ", a falta de que el cliente la confirme",
                    "la devolución pendiente" + ofOrder));
            case ORDER_CHOICE -> {
                String purpose = purpose(state.suspendedIntent().orElse(state.intent()));
                yield Optional.of(new Pending(
                        "que el cliente elija uno de los pedidos de la lista para " + purpose,
                        "la elección de pedido para " + purpose));
            }
            case TICKET_INFO -> Optional.of(new Pending(
                    "que el cliente describa de nuevo qué ha pasado para abrir la incidencia" + ofOrder,
                    "la incidencia que se estaba preparando" + ofOrder));
            case NOTHING -> Optional.empty();
        };
    }

    private static String purpose(Intent intent) {
        return switch (intent) {
            case CANCEL -> "cancelarlo";
            case RETURN -> "devolverlo";
            case TRACKING -> "consultar su envío";
            case SUPPORT -> "abrir una incidencia";
            default -> "la gestión en curso";
        };
    }

    private record Pending(String waiting, String discarded) {
    }
}
