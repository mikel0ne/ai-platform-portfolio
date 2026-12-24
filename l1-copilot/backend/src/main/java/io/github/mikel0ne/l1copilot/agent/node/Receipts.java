package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Treatment;
import io.github.mikel0ne.l1copilot.domain.OrderStatus;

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
