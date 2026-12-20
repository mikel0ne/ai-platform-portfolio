package io.github.mikel0ne.l1copilot.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.github.mikel0ne.l1copilot.agent.UiAction;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * A turn is either free text (message) or an explicit action (action + orderId); with an action the message is
 * optional and ignored, so a click can never carry text that reaches the model.
 */
public record ChatRequest(
        @NotBlank @Size(max = 64) String conversationId,
        @Size(max = 2000) String message,
        UiAction action,
        Long orderId) {

    @JsonIgnore
    @AssertTrue(message = "a message is required unless an action is sent, and orderId goes only with an action")
    public boolean isConsistent() {
        if (action == null) {
            return message != null && !message.isBlank() && orderId == null;
        }
        return orderId != null && orderId > 0;
    }
}
