package io.github.mikel0ne.l1copilot.dto;

import java.io.Serializable;

/** The incident exactly as it will be created; orderId is null when it is not about an order of the customer. */
public record TicketPreviewDto(String subject, String description, Long orderId) implements Serializable {
}
