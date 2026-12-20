package io.github.mikel0ne.l1copilot.service;

import io.github.mikel0ne.l1copilot.agent.Treatment;
import io.github.mikel0ne.l1copilot.dto.ConfirmActionDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ConversationCardsTest {

    @Test
    @DisplayName("The return card does not claim a label exists yet: it is generated only on confirmation")
    void returnCardWarningIsConditional() {
        ConfirmActionDto tu = ConversationService.returnConfirmation(7L, Treatment.TU);
        ConfirmActionDto usted = ConversationService.returnConfirmation(7L, Treatment.USTED);

        assertThat(tu.warning()).isEqualTo("La etiqueta de devolución solo se generará si lo confirmas.");
        assertThat(usted.warning()).isEqualTo("La etiqueta de devolución solo se generará si lo confirma.");
        assertThat(tu.warning()).doesNotContain("Se generará");
    }
}
