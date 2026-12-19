package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.Turn;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

// Fixed text without an LLM: a blocked message must not reach any prompt that writes the reply.
@Component
@Slf4j
public class BlockedNode implements NodeAction<SupportState> {

    public static final String REPLY = "La acción solicitada no está permitida.";

    @Override
    public Map<String, Object> apply(SupportState state) {
        log.debug("---BLOCKED--- safetyScore={}", state.safetyScore().orElse(null));
        return Map.of(
                SupportState.REPLY, REPLY,
                SupportState.HISTORY, List.of(Turn.agent(REPLY)));
    }
}
