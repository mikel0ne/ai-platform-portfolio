package io.github.mikel0ne.l1copilot.agent;

import java.util.Optional;

/** Explicit user actions (card and button clicks): they arrive as structured request fields, never as chat text. */
public enum UiAction {
    PICK_ORDER,
    CONFIRM_CANCEL,
    ABORT_CANCEL,
    CONFIRM_RETURN,
    ABORT_RETURN;

    /** Server-generated history line of a click, bracketed so it reads as a button press and not as typed text. */
    public String marker(long orderId) {
        return switch (this) {
            case PICK_ORDER -> "[El cliente ha elegido el pedido #" + orderId + "]";
            case CONFIRM_CANCEL -> "[El cliente ha confirmado la cancelación del pedido #" + orderId + "]";
            case ABORT_CANCEL -> "[El cliente ha rechazado cancelar el pedido #" + orderId + "]";
            case CONFIRM_RETURN -> "[El cliente ha confirmado la devolución del pedido #" + orderId + "]";
            case ABORT_RETURN -> "[El cliente ha rechazado iniciar la devolución del pedido #" + orderId + "]";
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
