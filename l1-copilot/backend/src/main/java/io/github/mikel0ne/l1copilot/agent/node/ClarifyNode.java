package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.Intent;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.Verdict;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

@Component
@Slf4j
public class ClarifyNode implements NodeAction<SupportState> {

    @Override
    public Map<String, Object> apply(SupportState state) {
        Intent suspected = state.intent();
        Verdict verdict = state.verdict();

        boolean lead = verdict == Verdict.DOUBT;
        log.debug("---CLARIFY--- suspected={} verdict={} (lead with suspicion={})", suspected, verdict, lead);

        String guess = switch (suspected) {
            case CANCEL -> "cancelar un pedido";
            case RETURN -> "iniciar la devolución de un pedido";
            default -> "esa gestión";
        };

        String instruction = lead
                ? "CLARIFY: el sistema cree que el usuario quería " + guess + ", pero no está "
                  + "seguro y no se ha ejecutado nada. Esa gestión es la opción principal "
                  + "(sobre el pedido en foco, si lo hay) y, como alternativas, caben una "
                  + "respuesta informativa o atender un comentario."
                : "CLARIFY: el sistema no cree que el usuario quisiera " + guess + " y no se ha "
                  + "ejecutado nada. Se desconoce qué quiere en realidad. Las alternativas más "
                  + "probables son información general o un comentario que atender con "
                  + "naturalidad; " + guess + " solo queda como última opción.";

        Map<String, Object> updates = new HashMap<>();
        updates.put(SupportState.TOOL_RESULT, instruction);

        updates.put(SupportState.AWAITING, Awaiting.NOTHING.name());
        if (lead) {
            updates.put(SupportState.OFFERED_INTENT, suspected.name());
            updates.put(SupportState.OFFERED_ORDER_ID, state.proposedOrderId().orElse(0L));
        }
        return updates;
    }
}
