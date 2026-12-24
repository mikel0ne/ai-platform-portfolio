package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
@Slf4j
public class FallbackNode implements NodeAction<SupportState> {

    private static final String CAPABILITIES = "Hecho: el mensaje del usuario queda fuera de las "
            + "gestiones soportadas. Las capacidades disponibles son: informar del estado de "
            + "envíos, cancelar pedidos, iniciar la devolución de pedidos entregados, abrir "
            + "incidencias para un agente humano, consultar las incidencias ya abiertas y su "
            + "estado, y responder dudas generales sobre envíos, devoluciones, pagos o garantía. "
            + "No existe ninguna otra tarea que se pueda ofrecer.";

    private static final String CLARIFY = "Hecho: el mensaje del usuario es poco claro y no indica "
            + "qué gestión quiere. Hay un pedido en foco (ver PEDIDO_EN_FOCO) sobre el que se "
            + "puede consultar el envío, cancelarlo, devolverlo si ya está entregado o abrir una "
            + "incidencia, y además se pueden resolver dudas generales. No procede presentar "
            + "todas las capacidades.";

    private static final String CLARIFY_ESCALATE = "Hecho: el usuario vuelve a decir algo poco "
            + "claro sobre el pedido en foco (ver PEDIDO_EN_FOCO). Con ese pedido se puede "
            + "consultar el envío, cancelarlo, devolverlo o abrir una incidencia, o resolver una "
            + "duda general. Si prefiere empezar de cero, puede volver al menú principal.";

    private static final String DRAFT_PENDING = "Hecho: el mensaje del usuario no confirma ni descarta con "
            + "claridad el borrador de incidencia, que sigue pendiente y la interfaz vuelve a mostrar justo debajo. "
            + "Todavía no se ha creado nada: para crearla hay que pulsar el botón de confirmar; para cambiarla, "
            + "escribir qué falta.";

    @Override
    public Map<String, Object> apply(SupportState state) {
        if (state.awaiting() == Awaiting.TICKET_CONFIRM) {
            return Map.of(SupportState.TOOL_RESULT, DRAFT_PENDING, SupportState.PENDING_TICKET, true);
        }
        int attempts = state.clarifyAttempts();
        log.debug("---FALLBACK--- clarifyAttempts={}", attempts);

        String toolResult = attempts >= 2 ? CLARIFY_ESCALATE
                : attempts == 1 ? CLARIFY
                : CAPABILITIES;

        return Map.of(
                SupportState.TOOL_RESULT, toolResult,
                SupportState.AWAITING, Awaiting.NOTHING.name());
    }
}
