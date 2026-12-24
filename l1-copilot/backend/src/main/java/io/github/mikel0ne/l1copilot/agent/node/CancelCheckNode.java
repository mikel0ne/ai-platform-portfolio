package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.Treatment;
import io.github.mikel0ne.l1copilot.domain.OrderStatus;
import io.github.mikel0ne.l1copilot.dto.result.CancellationCheck;
import io.github.mikel0ne.l1copilot.service.OrderService;
import org.springframework.stereotype.Component;

@Component
public class CancelCheckNode extends OrderActionCheckNode {

    private final OrderService orderService;

    public CancelCheckNode(OrderService orderService) {
        super(SupportState.CANCELLABLE, SupportState.PENDING_CANCEL_ID, Awaiting.CANCEL_CONFIRM);
        this.orderService = orderService;
    }

    @Override
    Eligibility check(long orderId, String userId) {
        CancellationCheck check = orderService.checkCancellable(orderId, userId);
        return Eligibility.of(check.cancellable(), check.status(), check.description());
    }

    @Override
    String refusal(long orderId, Eligibility eligibility) {
        if (eligibility.status() == OrderStatus.CANCELLED) {
            return String.format(
                    "Hechos sobre el pedido #%d que hay que transmitir al cliente: ya está "
                    + "cancelado; la cancelación es una acción irreversible que no puede "
                    + "repetirse, así que no procede volver a cancelarlo. El cliente puede "
                    + "necesitar información (por ejemplo sobre el reembolso o las políticas de "
                    + "cancelación) o tener algún problema con esa cancelación; quédate a su "
                    + "disposición para ayudarle con ello, sin dar por hecho que quiere abrir "
                    + "una incidencia ni ofrecérsela salvo que la pida.", orderId);
        }
        if (eligibility.status() == OrderStatus.DELIVERED) {
            return String.format(
                    "Hechos sobre el pedido #%d que hay que transmitir al cliente: ya está "
                    + "ENTREGADO, por lo que no es posible cancelarlo. Lo que procede en su lugar "
                    + "es una DEVOLUCIÓN: explícaselo y ofrécete a iniciar la devolución de este "
                    + "pedido (no una incidencia). No prometas plazos ni inventes datos.", orderId);
        }
        return eligibility.description();
    }

    @Override
    String refusedReceipt(long orderId, OrderStatus status, Treatment treatment) {
        return Receipts.cancellationRefused(orderId, status, treatment);
    }

    @Override
    String declined(long orderId) {
        return String.format("El usuario ha decidido NO cancelar el pedido #%d. La cancelación queda "
                + "descartada.", orderId);
    }

    @Override
    String confirmationRequest(Eligibility eligibility) {
        return String.format("%s. Hay que pedir al usuario que confirme la cancelación con el botón de "
                + "confirmación (acción irreversible).", eligibility.description());
    }
}
