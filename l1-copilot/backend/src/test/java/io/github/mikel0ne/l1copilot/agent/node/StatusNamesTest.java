package io.github.mikel0ne.l1copilot.agent.node;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class StatusNamesTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            El pedido #202 se encuentra en estado PAID y puede cancelarse. | El pedido #202 se encuentra en estado pagado y puede cancelarse.
            Está IN_DELIVERY con SEUR.                                     | Está en reparto con SEUR.
            El pedido ya está pagado.                                      | El pedido ya está pagado.
            Tu tarjeta PREPAID no vale.                                    | Tu tarjeta PREPAID no vale.
            """)
    void theReplyNeverShowsTheInternalStatusName(String reply, String expected) {
        assertThat(StatusNames.translate(reply)).isEqualTo(expected);
    }
}
