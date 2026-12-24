package io.github.mikel0ne.l1copilot.agent;

import io.github.mikel0ne.l1copilot.dto.ReturnCardDto;
import io.github.mikel0ne.l1copilot.dto.TicketCardDto;

import java.io.Serializable;
import java.util.List;

/** What the last confirmed action answered, so confirming it again repeats the answer instead of the action. */
public record ExecutedAction(UiAction action, long targetId, String receipt, List<TicketCardDto> tickets,
                             List<ReturnCardDto> returns) implements Serializable {

    public boolean matches(UiAction repeated, long repeatedTargetId) {
        return action == repeated && targetId == repeatedTargetId;
    }
}
