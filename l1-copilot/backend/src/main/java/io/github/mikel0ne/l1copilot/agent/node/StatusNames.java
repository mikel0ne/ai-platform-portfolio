package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.domain.OrderStatus;

import java.util.Arrays;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

// The responder reads the enum names in its facts and now and then copies one into the reply ("está en estado PAID").
final class StatusNames {

    private static final Pattern NAME = Pattern.compile(Arrays.stream(OrderStatus.values())
            .map(OrderStatus::name).collect(Collectors.joining("|", "\\b(?:", ")\\b")));

    private StatusNames() {
    }

    static String translate(String reply) {
        return NAME.matcher(reply).replaceAll(match -> label(OrderStatus.valueOf(match.group())));
    }

    private static String label(OrderStatus status) {
        return switch (status) {
            case CREATED -> "creado";
            case PAID -> "pagado";
            case SHIPPED -> "enviado";
            case IN_DELIVERY -> "en reparto";
            case DELIVERED -> "entregado";
            case CANCELLED -> "cancelado";
            case RETURN_REQUESTED -> "en devolución";
        };
    }
}
