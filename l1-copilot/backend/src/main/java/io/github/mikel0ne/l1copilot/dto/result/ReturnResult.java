package io.github.mikel0ne.l1copilot.dto.result;

import io.github.mikel0ne.l1copilot.domain.OrderStatus;

import java.io.Serializable;

public record ReturnResult(Long orderId, boolean returned, OrderStatus status, String reference, String reason)
        implements Serializable {
}
