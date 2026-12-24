package io.github.mikel0ne.l1copilot.agent;

import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.model.chat.ChatModel;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier.RouterDecision;
import io.github.mikel0ne.l1copilot.agent.llm.Responder;
import io.github.mikel0ne.l1copilot.agent.llm.TicketWriter;
import io.github.mikel0ne.l1copilot.agent.llm.TicketWriter.TicketDraft;
import io.github.mikel0ne.l1copilot.agent.llm.Verifier;
import io.github.mikel0ne.l1copilot.domain.OrderStatus;
import io.github.mikel0ne.l1copilot.domain.repository.OrderRepository;
import io.github.mikel0ne.l1copilot.domain.repository.TicketRepository;
import io.github.mikel0ne.l1copilot.service.ConversationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = {
        "langchain4j.gemini.api-key=test-key",
        "copilot.safety-judge.enabled=false",
        "copilot.order-cache.ttl=0"})
@Transactional
class ExecutionReceiptTest {

    private static final String USER = "u-001";
    private static final String PROBLEM =
            "El portátil que me llegó ayer no enciende y trae la carcasa rota por una esquina";

    @MockitoBean
    private ChatModel chatModel;

    @MockitoBean
    private IntentClassifier classifier;

    @MockitoBean
    private Responder responder;

    @MockitoBean(name = "chattyResponder")
    private Responder chattyResponder;

    @MockitoBean
    private TicketWriter ticketWriter;

    @MockitoBean
    private Verifier verifier;

    @Autowired
    private ConversationService conversation;

    @Autowired
    private TicketRepository tickets;

    @Autowired
    private OrderRepository orders;

    @BeforeEach
    void theResponderFailsAfterTheCard() {
        when(verifier.verify(any(), any(), any())).thenReturn(new Verifier.Decision("SURE", ""));
        when(verifier.verify(any(), any(), any(), any())).thenReturn(new Verifier.Decision("SURE", ""));
        when(ticketWriter.draft(any())).thenReturn(new TicketDraft("Portátil que no enciende", "No enciende."));
        when(responder.write(any(), any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any()))
                .thenReturn("card")
                .thenThrow(new InternalServerException("503 high demand"));
    }

    private void ask(String intent, Long orderId, String conversationId, String message) {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision(intent, orderId, "NONE", "NONE", true));
        assertThat(conversation.chat(USER, conversationId, message).confirm()).isNotNull();
    }

    @Test
    @DisplayName("A cancellation is reported although no model answers")
    void cancellation() {
        ask("CANCEL", 456L, "r-cancel", "cancela el 456");

        var done = conversation.chat(USER, "r-cancel", null, UiAction.CONFIRM_CANCEL, 456L);

        assertThat(done.resolved()).isTrue();
        assertThat(done.reply()).contains("#456").contains("cancelado");
        assertThat(orders.findById(456L).orElseThrow().getStatus()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    @DisplayName("A return is reported with its reference and label although no model answers")
    void returnRequest() {
        ask("RETURN", 789L, "r-return", "devolver el 789");

        var done = conversation.chat(USER, "r-return", null, UiAction.CONFIRM_RETURN, 789L);

        assertThat(done.reply()).contains("RET-0789").contains("etiqueta");
        assertThat(done.returns()).hasSize(1);
        assertThat(conversation.chat(USER, "r-return", null, UiAction.CONFIRM_RETURN, 789L)).isEqualTo(done);
    }

    @Test
    @DisplayName("A ticket is reported with its code although no model answers")
    void ticket() {
        ask("SUPPORT", 123L, "r-ticket", PROBLEM);

        var done = conversation.chat(USER, "r-ticket", null, UiAction.CONFIRM_TICKET, 1L);

        assertThat(done.tickets()).hasSize(1);
        assertThat(done.reply()).contains(done.tickets().get(0).code());
        int filed = tickets.findByUserIdOrderByCreatedAtDesc(USER).size();
        assertThat(conversation.chat(USER, "r-ticket", null, UiAction.CONFIRM_TICKET, 1L)).isEqualTo(done);
        assertThat(tickets.findByUserIdOrderByCreatedAtDesc(USER)).hasSize(filed);
    }

    @Test
    @DisplayName("A cancellation refused when executing is explained by code: the order was shipped after the card was shown")
    void refusedCancellation() {
        ask("CANCEL", 456L, "r-shipped", "cancela el 456");
        orders.findById(456L).orElseThrow().setStatus(OrderStatus.SHIPPED);

        var refused = conversation.chat(USER, "r-shipped", null, UiAction.CONFIRM_CANCEL, 456L);

        assertThat(refused.resolved()).isFalse();
        assertThat(refused.reply()).contains("No he podido cancelar tu pedido #456").contains("enviado");
        assertThat(orders.findById(456L).orElseThrow().getStatus()).isEqualTo(OrderStatus.SHIPPED);
    }

    @Test
    @DisplayName("A return refused when executing is explained by code, with the label when it was already started elsewhere")
    void refusedReturn() {
        ask("RETURN", 789L, "r-again", "devolver el 789");
        orders.findById(789L).orElseThrow().setStatus(OrderStatus.RETURN_REQUESTED);

        var refused = conversation.chat(USER, "r-again", null, UiAction.CONFIRM_RETURN, 789L);

        assertThat(refused.reply()).contains("la devolución de tu pedido #789 ya estaba iniciada");
        assertThat(refused.returns()).hasSize(1);
    }
}
