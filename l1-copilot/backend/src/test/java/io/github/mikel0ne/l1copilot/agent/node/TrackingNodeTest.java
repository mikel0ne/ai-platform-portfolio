package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.dto.result.ShipmentStatus;
import io.github.mikel0ne.l1copilot.service.OrderService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TrackingNodeTest {

    // Already the 28th in Madrid, still the 27th in UTC.
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-27T23:30:00Z"), ZoneId.of("Europe/Madrid"));
    private final OrderService orderService = mock(OrderService.class);
    private final TrackingNode node = new TrackingNode(orderService, clock);

    @ParameterizedTest
    @CsvSource({
            "CREATED, 2026-12-27, true", "PAID, 2026-12-27, true", "SHIPPED, 2026-12-27, true", "IN_DELIVERY, 2026-12-27, true",
            "SHIPPED, 2026-12-28, false", "SHIPPED, 2026-12-29, false", "SHIPPED, , false",
            "DELIVERED, 2026-12-27, false", "CANCELLED, 2026-12-27, false"})
    void says_that_the_estimated_date_has_passed_only_for_orders_still_to_arrive(String status, LocalDate estimated, boolean late) {
        when(orderService.trackShipment(7L, "u-001"))
                .thenReturn(new ShipmentStatus(7L, "Teclado", status, estimated, null, null));
        Map<String, Object> data = new HashMap<>(SupportState.TURN_RESETS);
        data.putAll(Map.of(SupportState.USER_ID, "u-001", SupportState.ORDER_ID, 7L));

        String result = (String) node.apply(new SupportState(data)).get(SupportState.TOOL_RESULT);

        assertThat(result.endsWith("(esa fecha ya ha pasado y el pedido todavía no consta como entregado)"))
                .as(result).isEqualTo(late);
    }
}
