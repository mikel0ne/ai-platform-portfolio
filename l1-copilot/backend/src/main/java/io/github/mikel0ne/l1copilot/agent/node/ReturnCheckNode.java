package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.Treatment;
import io.github.mikel0ne.l1copilot.domain.OrderStatus;
import io.github.mikel0ne.l1copilot.dto.result.ReturnCheck;
import io.github.mikel0ne.l1copilot.service.OrderService;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
public class ReturnCheckNode extends OrderActionCheckNode {

    private final OrderService orderService;

    public ReturnCheckNode(OrderService orderService) {
        super(SupportState.RETURNABLE, SupportState.PENDING_RETURN_ID, Awaiting.RETURN_CONFIRM);
        this.orderService = orderService;
    }

    @Override
    Eligibility check(long orderId, String userId) {
        ReturnCheck check = orderService.checkReturnable(orderId, userId);
        return Eligibility.of(check.returnable(), check.status(), check.description());
    }

    @Override
    String refusal(long orderId, Eligibility eligibility) {
        if (eligibility.status() == OrderStatus.RETURN_REQUESTED) {
            return String.format(
                    "Hechos sobre el pedido #%d que hay que transmitir al cliente: su devolución "
                    + "YA está iniciada, así que no procede volver a solicitarla. Justo debajo la "
                    + "interfaz muestra un enlace a la etiqueta de devolución que el usuario puede "
                    + "abrir para consultarla o reimprimirla. Si describe un problema concreto con "
                    + "el proceso o el producto, la vía es abrir una incidencia, no una nueva "
                    + "devolución.", orderId);
        }
        if (eligibility.status() == OrderStatus.CANCELLED) {
            return String.format(
                    "Hechos sobre el pedido #%d: está cancelado, por lo que no procede devolverlo "
                    + "(no llegó a entregarse). Atiende cualquier otra duda que tenga.", orderId);
        }
        return String.format(
                "%s. Hechos que hay que transmitir al cliente: la devolución solo es posible "
                + "una vez el pedido se ha ENTREGADO; todavía no lo está, así que la vía es "
                + "esperar a recibirlo y, ya entregado, solicitar la devolución. No prometas "
                + "plazos ni inventes datos.", eligibility.description());
    }

    @Override
    void onRefusal(SupportState state, long orderId, Eligibility eligibility, Map<String, Object> updates) {
        if (eligibility.status() == OrderStatus.RETURN_REQUESTED) {
            updates.put(SupportState.RETURN_CARDS,
                    orderService.findReturnCard(orderId, state.userId()).stream().toList());
        }
    }

    @Override
    String refusedReceipt(long orderId, OrderStatus status, Treatment treatment) {
        return Receipts.returnRefused(orderId, status, treatment);
    }

    @Override
    String declined(long orderId) {
        return String.format("El usuario ha decidido NO devolver el pedido #%d. La devolución queda "
                + "descartada.", orderId);
    }

    @Override
    String confirmationRequest(Eligibility eligibility) {
        return String.format("%s. Hay que pedir al usuario que confirme con el botón que quiere iniciar la "
                + "devolución de este pedido. Todavía no se ha iniciado nada ni se ha generado ninguna "
                + "etiqueta de devolución: solo se generará si el usuario confirma.", eligibility.description());
    }
}
