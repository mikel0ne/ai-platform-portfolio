package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Intent;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.Turn;
import io.github.mikel0ne.l1copilot.agent.llm.Responder;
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

        Responder writer = state.intent() == Intent.CHATTY && !state.blocked() ? chattyResponder : responder;

        String written = writer.write(
                state.intent().name(),
                state.awaiting().name(),
                state.toolResult().isBlank() ? "(sin datos)" : state.toolResult(),
                state.blocked() ? Turn.BLOCKED_TEXT : state.userMessage(),
                !state.orderCards().isEmpty() || !state.ticketCards().isEmpty(),
                describeFocusOrder(state),
                state.treatment().name(),
                state.tentative(),
                history.responder().render(state.history()));
        String reply = state.blockFinal() ? BlockedNode.FINAL_NOTICE + " " + written.strip() : written;

        return Map.of(
                SupportState.REPLY, reply,
                SupportState.HISTORY, List.of(Turn.agent(reply)));
    }

    private String describeFocusOrder(SupportState state) {
        return state.orderId()
                .flatMap(id -> orderService.findOrder(id, state.userId()))
                .map(o -> "#" + o.id() + " '" + o.description() + "' (" + o.status() + ")")
                .orElse("(ninguno)");
    }
}
