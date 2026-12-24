package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.Treatment;
import io.github.mikel0ne.l1copilot.domain.OrderStatus;

import java.util.Optional;

// What was executed, or refused when executing, is told by code: with a model in between, its outage would hide an action already committed.
final class Receipts {

    private Receipts() {
    }

    static String cancelled(long orderId, Treatment treatment) {
        return treatment == Treatment.USTED
                ? "Hecho: su pedido #%d queda cancelado. ¿Puedo ayudarle en algo más?".formatted(orderId)
                : "Hecho: tu pedido #%d queda cancelado. ¿Te ayudo con algo más?".formatted(orderId);
    }

    static String cancellationRefused(long orderId, OrderStatus status, Treatment treatment) {
        String order = (treatment == Treatment.USTED ? "su pedido #%d" : "tu pedido #%d").formatted(orderId);
        if (status == OrderStatus.CANCELLED) {
            return "No he cambiado nada: %s ya estaba cancelado.".formatted(order);
        }
        String refused = "No he podido cancelar %s: ahora está %s y ya no admite la cancelación. No se ha cambiado nada."
                .formatted(order, label(status));
        if (status != OrderStatus.DELIVERED) {
            return refused;
        }
        return refused + (treatment == Treatment.USTED ? " Si lo desea, puede devolverlo." : " Si quieres, puedes devolverlo.");
    }

    static String returnRefused(long orderId, OrderStatus status, Treatment treatment) {
        String order = (treatment == Treatment.USTED ? "su pedido #%d" : "tu pedido #%d").formatted(orderId);
        return status == OrderStatus.RETURN_REQUESTED
                ? "No he cambiado nada: la devolución de %s ya estaba iniciada.".formatted(order)
                : "No he podido iniciar la devolución de %s: ahora está %s y no la admite. No se ha cambiado nada."
                        .formatted(order, label(status));
    }

    /** What to say beside the card of this turn when no model can write it; empty when the turn shows no card. */
    static Optional<String> pendingStep(SupportState state) {
        boolean usted = state.treatment() == Treatment.USTED;
        String nothingDone = "Todavía no se ha ejecutado nada. ";
        if (state.pendingCancelId().isPresent()) {
            return Optional.of(nothingDone + (usted ? "Si quiere cancelar su pedido #%d, confírmelo aquí debajo."
                    : "Si quieres cancelar tu pedido #%d, confírmalo aquí debajo.").formatted(state.pendingCancelId().get()));
        }
        if (state.pendingReturnId().isPresent()) {
            return Optional.of(nothingDone + (usted ? "Si quiere devolver su pedido #%d, confírmelo aquí debajo."
                    : "Si quieres devolver tu pedido #%d, confírmalo aquí debajo.").formatted(state.pendingReturnId().get()));
        }
        if (state.pendingTicket()) {
            return Optional.of("La incidencia todavía no se ha abierto. " + (usted ? "Revise el borrador y confírmelo aquí debajo."
                    : "Revisa el borrador y confírmalo aquí debajo."));
        }
        if (state.awaiting() == Awaiting.ORDER_CHOICE && !state.orderCards().isEmpty()) {
            return Optional.of(usted ? "Elija uno de estos pedidos para continuar." : "Elige uno de estos pedidos para continuar.");
        }
        return Optional.empty();
    }

    private static String label(OrderStatus status) {
        return switch (status) {
            case CREATED -> "creado, sin pagar";
            case PAID -> "pagado, pendiente de envío";
            case SHIPPED -> "enviado";
            case IN_DELIVERY -> "en reparto";
            case DELIVERED -> "entregado";
            case CANCELLED -> "cancelado";
            case RETURN_REQUESTED -> "en devolución";
        };
    }

    static String returnStarted(String reference, long orderId, Treatment treatment) {
        return treatment == Treatment.USTED
                ? ("La devolución %s de su pedido #%d está iniciada. Aquí debajo tiene la etiqueta: imprímala, péguela en "
                        + "el paquete y entréguelo al transportista.").formatted(reference, orderId)
                : ("La devolución %s de tu pedido #%d está iniciada. Aquí debajo tienes la etiqueta: imprímela, pégala en "
                        + "el paquete y entrégalo al transportista.").formatted(reference, orderId);
    }

    static String ticketCreated(String code, Treatment treatment) {
        return treatment == Treatment.USTED
                ? "La incidencia %s está abierta. Una persona del equipo se pondrá en contacto con usted; aquí debajo puede ver el detalle."
                        .formatted(code)
                : "La incidencia %s está abierta. Una persona del equipo se pondrá en contacto contigo; aquí debajo puedes ver el detalle."
                        .formatted(code);
    }
}
