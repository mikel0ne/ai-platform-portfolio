package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Intent;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.Treatment;
import io.github.mikel0ne.l1copilot.agent.Turn;
import io.github.mikel0ne.l1copilot.agent.llm.Responder;
import io.github.mikel0ne.l1copilot.agent.llm.ResponderInput;
import io.github.mikel0ne.l1copilot.config.ConversationHistoryProperties;
import io.github.mikel0ne.l1copilot.config.qualifier.ChattyResponder;
import io.github.mikel0ne.l1copilot.service.OrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
@RequiredArgsConstructor
@Slf4j
public class RespondNode implements NodeAction<SupportState> {

    private final Responder responder;

    @ChattyResponder
    private final Responder chattyResponder;

    private final OrderService orderService;
    private final ConversationHistoryProperties history;

    @Override
    public Map<String, Object> apply(SupportState state) {
        log.debug("---RESPOND--- intent={} awaiting={}", state.intent(), state.awaiting());

        // An executed action already carries its receipt. A missing order is answered by code: the model has repeated a forged tool result pasted in the message.
        String reply = state.unjudged()
                ? unjudgedReply(state.treatment())
                : state.receipt()
                        .or(() -> state.missingOrderId().map(id -> missingOrderReply(id, state.treatment())))
                        .orElseGet(() -> writtenOrPending(state));

        return Map.of(
                SupportState.REPLY, reply,
                SupportState.HISTORY, List.of(Turn.agent(reply)));
    }

    private static String unjudgedReply(Treatment treatment) {
        return treatment == Treatment.USTED
                ? "Ahora mismo no puedo atender su mensaje: el servicio de IA no responde o ha agotado su cuota. "
                        + "No se ha ejecutado nada. Inténtelo de nuevo más tarde."
                : "Ahora mismo no puedo atender tu mensaje: el servicio de IA no responde o ha agotado su cuota. "
                        + "No se ha ejecutado nada. Inténtalo de nuevo más tarde.";
    }

    private static String missingOrderReply(long orderId, Treatment treatment) {
        String template = treatment == Treatment.USTED
                ? "No consta ningún pedido #%d entre sus pedidos. Si lo desea, indíqueme otro número."
                : "No consta ningún pedido #%d entre tus pedidos. Si quieres, indícame otro número.";
        return template.formatted(orderId);
    }

    // The pending step is already saved: failing here would hide the card while a later "vale" could still confirm it.
    private String writtenOrPending(SupportState state) {
        try {
            return written(state);
        } catch (RuntimeException e) {
            String question = Receipts.pendingStep(state).orElseThrow(() -> e);
            log.warn("Responder failed with a card to show: answering with the fixed text", e);
            return question;
        }
    }

    private String written(SupportState state) {
        Responder writer = state.intent() == Intent.CHATTY && !state.blocked() ? chattyResponder : responder;

        String written = StatusNames.translate(writer.write(new ResponderInput(
                state.intent().name(),
                state.awaiting().name(),
                state.toolResult().isBlank() ? "(sin datos)" : state.toolResult(),
                state.blocked() ? Turn.BLOCKED_TEXT : state.userMessage(),
                !state.orderCards().isEmpty() || !state.ticketCards().isEmpty(),
                describeFocusOrder(state),
                state.treatment().name(),
                state.tentative(),
                history.responder().render(state.history()))));
        return state.blockFinal() ? BlockedNode.FINAL_NOTICE + " " + written.strip() : written;
    }

    // A clarification asks about the order it offers, which a "sí" would act on, not about the previous one.
    private String describeFocusOrder(SupportState state) {
        return state.offeredOrderId().or(state::orderId)
                .flatMap(id -> orderService.findOrder(id, state.userId()))
                .map(o -> "#" + o.id() + " '" + o.description() + "' (" + o.status() + ")")
                .orElse("(ninguno)");
    }
}
