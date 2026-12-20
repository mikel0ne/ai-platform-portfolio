package io.github.mikel0ne.l1copilot.agent;

import java.util.Optional;

/** Explicit user actions (card and button clicks): they arrive as structured request fields, never as chat text. */
public enum UiAction {
    PICK_ORDER,
    CONFIRM_CANCEL,
    ABORT_CANCEL,
    CONFIRM_RETURN,
    ABORT_RETURN;

    /** Server-generated chat text of the action: the client's own message is never trusted for it. */
    public String label(long orderId) {
        return switch (this) {
            case PICK_ORDER -> "Pedido #" + orderId;
            case CONFIRM_CANCEL -> "Sí, cancelar el pedido #" + orderId;
            case ABORT_CANCEL -> "No, conservar el pedido #" + orderId;
            case CONFIRM_RETURN -> "Sí, iniciar la devolución del pedido #" + orderId;
            case ABORT_RETURN -> "No, no iniciar la devolución del pedido #" + orderId;
        };
    }

    public static Optional<UiAction> fromState(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(valueOf(value));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
