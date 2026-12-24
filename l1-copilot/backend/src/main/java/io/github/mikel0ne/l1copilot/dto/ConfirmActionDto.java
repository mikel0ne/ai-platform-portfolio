package io.github.mikel0ne.l1copilot.dto;

import io.github.mikel0ne.l1copilot.agent.UiAction;

/** Exactly one of orderId and draftId is set: the target the pressed button must send back. */
public record ConfirmActionDto(Long orderId, Long draftId, TicketPreviewDto ticket, String title, String warning,
                               String confirmLabel, UiAction confirmAction,
                               String cancelLabel, UiAction cancelAction) {
}
