package io.github.mikel0ne.l1copilot.dto.result;

import io.github.mikel0ne.l1copilot.domain.OrderStatus;

import java.io.Serializable;

public record CancellationResult(Long orderId, boolean cancelled, OrderStatus status, String reason)
        implements Serializable {
}
