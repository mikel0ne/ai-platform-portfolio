package io.github.mikel0ne.l1copilot.dto;

import io.github.mikel0ne.l1copilot.agent.UiAction;

public record ConfirmActionDto(Long orderId, String title, String warning,
                               String confirmLabel, UiAction confirmAction,
                               String cancelLabel, UiAction cancelAction) {
}
