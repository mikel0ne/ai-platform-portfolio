package io.github.mikel0ne.l1copilot.dto;

import io.github.mikel0ne.l1copilot.domain.Order;

import java.io.Serializable;

public record ReturnCardDto(Long id, String code, String description, String status, String createdAt)
        implements Serializable {

    public static ReturnCardDto from(Order order) {
        return new ReturnCardDto(order.getId(), code(order.getId()), order.getDescription(),
                order.getStatus().name(), requestedAt(order));
    }

    // Null for the returns started before the date was stored.
    static String requestedAt(Order order) {
        return order.getReturnRequestedAt() == null ? null : order.getReturnRequestedAt().toString();
    }

    public static String code(long orderId) {
        return String.format("RET-%04d", orderId);
    }
}
