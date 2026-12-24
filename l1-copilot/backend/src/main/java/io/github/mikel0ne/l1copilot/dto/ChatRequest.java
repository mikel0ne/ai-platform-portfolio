package io.github.mikel0ne.l1copilot.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.github.mikel0ne.l1copilot.agent.UiAction;
import io.github.mikel0ne.l1copilot.agent.llm.PromptData;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * A turn is either free text (message) or an explicit action (action + the orderId or draftId it targets), never both, so a click can
 * never carry text that reaches the model.
 */
public record ChatRequest(
        @NotBlank @Size(max = 64) String conversationId,
        @Size(max = 2000) String message,
        UiAction action,
        Long orderId,
        Long draftId) {

    @JsonIgnore
    @AssertTrue(message = "a turn carries either a message or an action with its target, never both")
    public boolean isConsistent() {
        if (action == null) {
            return message != null && !PromptData.withoutInvisible(message).isBlank() && orderId == null && draftId == null;
        }
        Long unused = action.targetsDraft() ? orderId : draftId;
        return message == null && unused == null && targetId() != null && targetId() > 0;
    }

    @JsonIgnore
    public Long targetId() {
        return action != null && action.targetsDraft() ? draftId : orderId;
    }
}
