package io.github.mikel0ne.l1copilot.dto;

import io.github.mikel0ne.l1copilot.dto.result.OrderSummary;

import java.io.Serializable;

public record OrderCardDto(Long id, String description, String status, String imageUrl) implements Serializable {

    public static OrderCardDto of(OrderSummary order) {
        return new OrderCardDto(order.id(), order.description(), order.status(), order.imageUrl());
    }
}
