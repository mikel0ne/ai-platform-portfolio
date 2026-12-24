package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Treatment;

// What was executed is told by code: with a model in between, its outage would hide an action already committed.
final class Receipts {

    private Receipts() {
    }

    static String cancelled(long orderId, Treatment treatment) {
        return treatment == Treatment.USTED
                ? "Hecho: su pedido #%d queda cancelado. ¿Puedo ayudarle en algo más?".formatted(orderId)
                : "Hecho: tu pedido #%d queda cancelado. ¿Te ayudo con algo más?".formatted(orderId);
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
