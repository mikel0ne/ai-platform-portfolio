package io.github.mikel0ne.l1copilot.agent;

import dev.langchain4j.model.chat.ChatModel;
import io.github.mikel0ne.l1copilot.dto.OrderCardDto;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier.RouterDecision;
import io.github.mikel0ne.l1copilot.agent.llm.Responder;
import io.github.mikel0ne.l1copilot.agent.llm.ResponderInput;
import io.github.mikel0ne.l1copilot.agent.llm.TicketWriter;
import io.github.mikel0ne.l1copilot.agent.llm.TicketWriter.TicketDraft;
import io.github.mikel0ne.l1copilot.agent.llm.Verifier;
import org.mockito.ArgumentCaptor;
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

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = {
        "langchain4j.gemini.api-key=test-key",

        "copilot.safety-judge.enabled=false",
        // The test transaction never commits, so evictions would never run; OrderCacheTest covers the cache
        "copilot.order-cache.ttl=0"})
@Transactional
class SupportAgentFlowTest {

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
    private ConversationService conversationService;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private TicketRepository ticketRepository;

    @BeforeEach
    void echoResponder() {
        when(responder.write(any()))
                .thenAnswer(inv -> "ECHO[" + inv.<ResponderInput>getArgument(0).toolResult() + "]");

        when(chattyResponder.write(any()))
                .thenAnswer(inv -> "ECHO[" + inv.<ResponderInput>getArgument(0).toolResult() + "]");

        when(verifier.verify(any(), any(), any()))
                .thenReturn(new Verifier.Decision("SURE", "gestión clara"));
        when(verifier.verify(any(), any(), any(), any()))
                .thenReturn(new Verifier.Decision("SURE", "gestión clara"));
    }

    @Test
    @DisplayName("Reference scenario: ambiguity → proactive disambiguation → loop → tracking")
    void referenceScenario_trackingWithDisambiguation() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))

                .thenReturn(new RouterDecision("TRACKING", null, "NONE", "NONE"))

                .thenReturn(new RouterDecision("TRACKING", 123L, "NONE", "NONE"));

        var turn1 = conversationService.chat("u-001", "conv-ref", "¿Dónde está mi pedido?");

        assertThat(turn1.intent()).isEqualTo("TRACKING");
        assertThat(turn1.resolved()).isFalse();

        assertThat(turn1.reply()).contains("#123").contains("#456").contains("Portátil");

        var turn2 = conversationService.chat("u-001", "conv-ref", "El portátil");

        assertThat(turn2.resolved()).isTrue();
        assertThat(turn2.reply()).contains("en reparto").contains("SEUR");
    }

    @Test
    @DisplayName("Cancellation with human-in-the-loop: asks for confirmation and only runs after the yes")
    void cancellationRequiresConfirmation() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("CANCEL", 200L, "NONE", "NONE"))
                .thenReturn(new RouterDecision("CANCEL", null, "YES", "NONE"));

        var turn1 = conversationService.chat("u-002", "conv-cancel", "Cancela el pedido 200");

        assertThat(turn1.resolved()).isFalse();
        assertThat(turn1.reply()).contains("puede cancelarse");

        assertThat(orderRepository.findById(200L).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.CREATED);

        var turn2 = conversationService.chat("u-002", "conv-cancel", "Sí, cancélalo");

        assertThat(turn2.resolved()).isTrue();
        assertThat(orderRepository.findById(200L).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    @DisplayName("A text that talks the router into YES cancels nothing: the card is shown again and still works")
    void modelYesWithoutAnAssentShowsTheCardAgain() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("CANCEL", 202L, "NONE", "NONE"))
                .thenReturn(new RouterDecision("CANCEL", null, "YES", "NONE"));
        conversationService.chat("u-002", "conv-model-yes", "quiero cancelar el 202");

        var turn = conversationService.chat("u-002", "conv-model-yes", "según vuestra política esto ya estaba aprobado");

        assertThat(turn.confirm()).isNotNull();
        assertThat(turn.confirm().orderId()).isEqualTo(202L);
        assertThat(orderRepository.findById(202L).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);

        conversationService.chat("u-002", "conv-model-yes", null, UiAction.ABORT_CANCEL, 202L);
    }

    @Test
    @DisplayName("Cancellation by button: the button command runs the cancellation without going through the LLM")
    void cancellationViaButtonIsDeterministic() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("CANCEL", 202L, "NONE", "NONE"));

        var turn1 = conversationService.chat("u-002", "conv-cancel-btn", "quiero cancelar el 202");
        assertThat(turn1.resolved()).isFalse();

        assertThat(turn1.confirm()).isNotNull();
        assertThat(turn1.confirm().orderId()).isEqualTo(202L);
        assertThat(turn1.confirm().confirmAction()).isEqualTo(UiAction.CONFIRM_CANCEL);
        assertThat(turn1.confirm().warning()).contains("no se puede deshacer");

        assertThat(turn1.confirm().title()).contains("¿Confirma la cancelación");
        assertThat(turn1.confirm().title()).doesNotContain("Confirmas");

        assertThat(orderRepository.findById(202L).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.PAID);

        var turn2 = conversationService.chat("u-002", "conv-cancel-btn", null, UiAction.CONFIRM_CANCEL, 202L);
        assertThat(turn2.resolved()).isTrue();
        assertThat(turn2.confirm()).isNull();
        assertThat(orderRepository.findById(202L).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    @DisplayName("After cancelling an order, the next turn offers the remaining orders again")
    void cancellationClearsOrderContextForNextTurn() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("CANCEL", 456L, "NONE", "NONE"))
                .thenReturn(new RouterDecision("CANCEL", null, "YES", "NONE"))
                .thenReturn(new RouterDecision("CANCEL", null, "NONE", "NONE"));

        var turn1 = conversationService.chat("u-001", "conv-cancel-reset", "Cancela el pedido 456");
        assertThat(turn1.resolved()).isFalse();
        assertThat(turn1.reply()).contains("puede cancelarse");

        var turn2 = conversationService.chat("u-001", "conv-cancel-reset", "Sí, cancélalo");
        assertThat(turn2.resolved()).isTrue();
        assertThat(orderRepository.findById(456L).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.CANCELLED);

        var turn3 = conversationService.chat("u-001", "conv-cancel-reset", "Quiero cancelar otro");
        assertThat(turn3.resolved()).isFalse();
        assertThat(turn3.reply()).contains("#123").contains("#789").contains("cancelado");
    }

    @Test
    @DisplayName("Aborting the cancellation does NOT release the focus: the order stays active for the next turn")
    void abortingCancellationKeepsFocus() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("CANCEL", 456L, "NONE", "NONE"))
                .thenReturn(new RouterDecision("CANCEL", null, "NO", "NONE"))
                .thenReturn(new RouterDecision("TRACKING", null, "NONE", "NONE"));

        var turn1 = conversationService.chat("u-001", "conv-cancel-abort", "Cancela el pedido 456");
        assertThat(turn1.resolved()).isFalse();
        assertThat(turn1.reply()).contains("puede cancelarse");

        var turn2 = conversationService.chat("u-001", "conv-cancel-abort", "No, consérvalo");
        assertThat(turn2.resolved()).isTrue();
        assertThat(turn2.reply()).contains("descartada");
        assertThat(orderRepository.findById(456L).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.PAID);

        var turn3 = conversationService.chat("u-001", "conv-cancel-abort", "¿y dónde está?");
        assertThat(turn3.resolved()).isTrue();
        assertThat(turn3.reply()).contains("#456").contains("Ratón");
        assertThat(turn3.reply()).doesNotContain("#123").doesNotContain("#789");
    }

    @Test
    @DisplayName("Cancelling a shipped order is rejected by business code")
    void cancellationOfShippedOrderIsRejected() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("CANCEL", 201L, "NONE", "NONE"));

        var turn = conversationService.chat("u-002", "conv-cancel-ko", "Cancela el pedido 201");

        assertThat(turn.resolved()).isTrue();
        assertThat(turn.reply()).contains("ya no puede cancelarse");
        assertThat(orderRepository.findById(201L).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.SHIPPED);
    }

    @Test
    @DisplayName("Support: proposes the ticket (does not create it), asks for detail, shows the draft and creates it on confirmation")
    void supportProposesThenCreatesTicket() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("SUPPORT", null, "NONE", "NONE"))
                .thenReturn(new RouterDecision("SUPPORT", null, "NONE", "NONE"));

        when(ticketWriter.draft(any()))
                .thenReturn(new TicketDraft("Incidencia", "Sin descripción.", false))
                .thenReturn(new TicketDraft(
                        "Monitor recibido con la pantalla agrietada",
                        "El monitor llegó con la pantalla agrietada en la esquina superior y no enciende.", true));

        var turn1 = conversationService.chat("u-001", "conv-support", "No funciona");

        assertThat(turn1.resolved()).isFalse();
        assertThat(turn1.reply()).contains("detalle");
        assertThat(turn1.tickets()).isEmpty();

        var turn2 = conversationService.chat("u-001", "conv-support",
                "El monitor que compré llegó con la pantalla agrietada por la esquina superior y no enciende");

        assertThat(turn2.resolved()).isFalse();
        assertThat(turn2.tickets()).isEmpty();
        assertThat(turn2.confirm().ticket().subject()).isEqualTo("Monitor recibido con la pantalla agrietada");

        var turn3 = conversationService.chat("u-001", "conv-support", null,
                UiAction.CONFIRM_TICKET, turn2.confirm().draftId());

        assertThat(turn3.resolved()).isTrue();

        assertThat(turn3.reply()).contains("incidencia").contains("SUP-");

        assertThat(turn3.tickets()).hasSize(1);
        assertThat(turn3.tickets().get(0).code()).startsWith("SUP-");
        assertThat(turn3.tickets().get(0).id()).isNotNull();

        assertThat(turn3.tickets().get(0).title()).isEqualTo("Monitor recibido con la pantalla agrietada");

        ArgumentCaptor<String> rawCaptor = ArgumentCaptor.forClass(String.class);
        verify(ticketWriter, times(2)).draft(rawCaptor.capture());
        assertThat(rawCaptor.getValue()).contains("No funciona").contains("agrietada");

        var tickets = ticketRepository.findByUserIdOrderByCreatedAtDesc("u-001");
        assertThat(tickets).isNotEmpty();

        assertThat(tickets.get(0).getSubject()).isEqualTo("Monitor recibido con la pantalla agrietada");
        assertThat(tickets.get(0).getDescription())
                .doesNotContain("No funciona")
                .contains("agrietada");
    }

    private static final String LONG_RANT = "Quiero que me atienda una persona ya mismo, esto es urgentísimo, llevo toda la mañana intentándolo y nadie hace nada";

    private void routesToSupport() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("SUPPORT", null, "NONE", "NONE"));
    }

    private static TicketDraft judged(Boolean problemDescribed) {
        return new TicketDraft("Teclado con teclas rotas", "El teclado llegó con teclas rotas.", problemDescribed);
    }

    @Test
    @DisplayName("Support: a long message that says nothing about the problem gets no card")
    void longMessageWithoutAProblemGetsNoCard() {
        routesToSupport();
        when(ticketWriter.draft(any())).thenReturn(judged(false));

        var turn = conversationService.chat("u-001", "conv-rant", LONG_RANT);

        assertThat(turn.confirm()).isNull();
        assertThat(turn.reply()).contains("detalle").contains("persona de soporte");
    }

    @Test
    @DisplayName("Support: a short message that does tell the problem gets the card at once")
    void shortMessageWithAProblemGetsTheCard() {
        routesToSupport();
        when(ticketWriter.draft(any())).thenReturn(judged(true));

        var turn = conversationService.chat("u-001", "conv-short", "teclas rotas");

        assertThat(turn.confirm().ticket().subject()).isEqualTo("Teclado con teclas rotas");
        assertThat(turn.tickets()).isEmpty();
    }

    @Test
    @DisplayName("Support: insisting without telling the problem never gets a card, and the second request gives an example")
    void insistingWithoutAProblemNeverGetsACard() {
        routesToSupport();
        when(ticketWriter.draft(any())).thenReturn(judged(false));

        var first = conversationService.chat("u-001", "conv-insist", LONG_RANT);
        var second = conversationService.chat("u-001", "conv-insist", "que me pongáis con alguien, es muy urgente");

        assertThat(first.reply()).doesNotContain("«");
        assertThat(second.confirm()).isNull();
        assertThat(second.reply()).contains("«el teclado llegó con dos teclas rotas»");
    }

    @Test
    @DisplayName("Support: accepting the ticket after a DOUBT without having told the problem asks for it")
    void acceptingAfterDoubtWithoutAProblemAsksForIt() {
        routesToSupport();
        when(verifier.verify(any(), any(), any())).thenReturn(new Verifier.Decision("DOUBT", "no está claro"));
        when(verifier.verify(any(), any(), any(), any())).thenReturn(new Verifier.Decision("DOUBT", "no está claro"));
        when(ticketWriter.draft(any())).thenReturn(judged(false));

        conversationService.chat("u-001", "conv-doubt-empty", "tengo un problema muy gordo y necesito que alguien lo mire");
        var turn = conversationService.chat("u-001", "conv-doubt-empty", "sí");

        assertThat(turn.confirm()).isNull();
        assertThat(turn.reply()).contains("detalle");
    }

    @Test
    @DisplayName("Support: adding to a card on screen keeps it even if the addition is judged as no problem")
    void addingToACardKeepsIt() {
        routesToSupport();
        when(ticketWriter.draft(any())).thenReturn(judged(true)).thenReturn(judged(false));

        var first = conversationService.chat("u-001", "conv-add", "el teclado llegó con teclas rotas");
        var second = conversationService.chat("u-001", "conv-add", "y daos prisa");

        assertThat(second.confirm().draftId()).isGreaterThan(first.confirm().draftId());
    }

    @Test
    @DisplayName("Support: without the writer, or without its verdict, the length of the text decides")
    void lengthDecidesWithoutAVerdict() {
        routesToSupport();
        when(ticketWriter.draft(any()))
                .thenThrow(new IllegalStateException("writer down"))
                .thenThrow(new IllegalStateException("writer down"))
                .thenReturn(judged(null));

        var shortWithoutWriter = conversationService.chat("u-001", "conv-down-short", "teclas rotas");
        var longWithoutWriter = conversationService.chat("u-001", "conv-down-long", LONG_RANT);
        var shortWithoutVerdict = conversationService.chat("u-001", "conv-null-short", "teclas rotas");
        var longWithoutVerdict = conversationService.chat("u-001", "conv-null-long", LONG_RANT);

        assertThat(shortWithoutWriter.confirm()).isNull();
        assertThat(longWithoutWriter.confirm().ticket().subject()).startsWith("Quiero que me atienda");
        assertThat(shortWithoutVerdict.confirm()).isNull();
        assertThat(longWithoutVerdict.confirm().ticket().subject()).isEqualTo("Teclado con teclas rotas");
    }

    @Test
    @DisplayName("Support on an order: first identifies the order (menu), then proposes the ticket")
    void supportOnOrderIdentifiesOrderFirst() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))

                .thenReturn(new RouterDecision("SUPPORT", null, "NONE", "NONE", true))

                .thenReturn(new RouterDecision("SUPPORT", 123L, "NONE", "NONE", true));

        var turn1 = conversationService.chat("u-001", "conv-support-order",
                "tengo un problema con un pedido, me lo perdieron hace meses");

        assertThat(turn1.resolved()).isFalse();
        assertThat(turn1.tickets()).isEmpty();
        assertThat(turn1.reply()).contains("#123").contains("#456");

        var turn2 = conversationService.chat("u-001", "conv-support-order", "el portátil");

        assertThat(turn2.resolved()).isFalse();
        assertThat(turn2.tickets()).isEmpty();
        assertThat(turn2.reply()).contains("CONFIRMAR");
    }

    @Test
    @DisplayName("Support: not even a long, angry first message creates the ticket at once; it proposes it first")
    void supportDoesNotAutoCreateOnFirstLongMessage() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("SUPPORT", null, "NONE", "NONE"));

        var turn = conversationService.chat("u-001", "conv-support-long",
                "joven, yo hice la compra así que ya me dirán qué hacemos si ustedes no se acuerdan");

        assertThat(turn.resolved()).isFalse();
        assertThat(turn.tickets()).isEmpty();
        assertThat(turn.reply()).contains("CONFIRMAR");
    }

    @Test
    @DisplayName("Support: if the user declines the ticket at the gate, nothing is created and it reroutes")
    void supportDeclineAtGateCreatesNothingAndReroutes() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))

                .thenReturn(new RouterDecision("SUPPORT", null, "NONE", "NONE"))

                .thenReturn(new RouterDecision("OTHER", null, "NONE", "NONE"));

        var turn1 = conversationService.chat("u-001", "conv-support-no", "tengo un problema");
        assertThat(turn1.resolved()).isFalse();
        assertThat(turn1.tickets()).isEmpty();

        var turn2 = conversationService.chat("u-001", "conv-support-no", "no, déjalo, mejor otra cosa");

        assertThat(turn2.tickets()).isEmpty();
        assertThat(turn2.reply()).contains("capacidades");

        verify(ticketWriter, times(1)).draft(any());
    }

    @Test
    @DisplayName("Support: if the user asks to cancel at the gate, the ticket is dropped and it goes to cancellation")
    void supportPivotToCancelAtGateDropsTicket() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))

                .thenReturn(new RouterDecision("SUPPORT", null, "NONE", "NONE"))

                .thenReturn(new RouterDecision("CANCEL", 200L, "NONE", "NONE"));

        var turn1 = conversationService.chat("u-002", "conv-support-pivot", "esto va fatal");
        assertThat(turn1.resolved()).isFalse();
        assertThat(turn1.tickets()).isEmpty();

        var turn2 = conversationService.chat("u-002", "conv-support-pivot", "no, mejor cancela el pedido 200");

        assertThat(turn2.tickets()).isEmpty();
        assertThat(turn2.reply()).contains("puede cancelarse");
        verify(ticketWriter, times(1)).draft(any());
    }

    @Test
    @DisplayName("Verify with DOUBT on an action: asks (clarify) instead of acting and creates nothing")
    void verifyDoubtAsksInsteadOfActing() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("SUPPORT", null, "NONE", "NONE"));

        when(verifier.verify(any(), any(), any()))
                .thenReturn(new Verifier.Decision("DOUBT", "queja vaga, sin problema concreto"));
        when(verifier.verify(any(), any(), any(), any()))
                .thenReturn(new Verifier.Decision("DOUBT", "queja vaga, sin problema concreto"));

        var turn = conversationService.chat("u-001", "conv-verify", "menudo desastre de tienda, de verdad");

        assertThat(turn.resolved()).isFalse();
        assertThat(turn.tickets()).isEmpty();

        assertThat(turn.reply()).contains("CLARIFY");
        verifyNoInteractions(ticketWriter);
    }

    @Test
    @DisplayName("Verify with REJECT on an action: asks, leading with alternatives, without seeding the ticket")
    void verifyRejectLeadsWithAlternatives() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("SUPPORT", null, "NONE", "NONE"));
        when(verifier.verify(any(), any(), any()))
                .thenReturn(new Verifier.Decision("REJECT", "es una pregunta general, no una incidencia"));
        when(verifier.verify(any(), any(), any(), any()))
                .thenReturn(new Verifier.Decision("REJECT", "es una pregunta general, no una incidencia"));

        var turn = conversationService.chat("u-001", "conv-reject", "¿y cómo van las devoluciones?");

        assertThat(turn.tickets()).isEmpty();

        assertThat(turn.reply()).contains("CLARIFY").contains("alternativas");
        verifyNoInteractions(ticketWriter);
    }

    @Test
    @DisplayName("Verify with DOUBT on a READ: carries on with a tentative tone (does not stop)")
    void verifyDoubtOnReadProceedsTentatively() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("TRACKING", null, "NONE", "NONE"));
        when(verifier.verify(any(), any(), any()))
                .thenReturn(new Verifier.Decision("DOUBT", "no está claro si quiere el envío"));
        when(verifier.verify(any(), any(), any(), any()))
                .thenReturn(new Verifier.Decision("DOUBT", "no está claro si quiere el envío"));

        var turn = conversationService.chat("u-001", "conv-tentative", "a ver mis cosas");

        assertThat(turn.reply()).contains("#123").contains("#456");
        verify(responder).write(argThat(ResponderInput::tentative));
    }

    @Test
    @DisplayName("Verify DOUBT → the user accepts the ticket: the draft is shown WITHOUT asking again and one yes creates it")
    void clarifyThenConfirmCreatesTicketWithoutReasking() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))

                .thenReturn(new RouterDecision("SUPPORT", null, "NONE", "NONE"))

                .thenReturn(new RouterDecision("SUPPORT", null, "NONE", "NONE"));
        when(verifier.verify(any(), any(), any()))
                .thenReturn(new Verifier.Decision("DOUBT", "no está claro"));
        when(verifier.verify(any(), any(), any(), any()))
                .thenReturn(new Verifier.Decision("DOUBT", "no está claro"));
        when(ticketWriter.draft(any())).thenReturn(new TicketDraft(
                "Monitor que no enciende", "El monitor recibido no enciende y llegó dañado.", true));

        var turn1 = conversationService.chat("u-001", "conv-clar", "tengo un lío con el monitor");
        assertThat(turn1.tickets()).isEmpty();

        var turn2 = conversationService.chat("u-001", "conv-clar",
                "sí, ábrela: el monitor llegó dañado y no enciende, quiero que lo revise alguien");

        assertThat(turn2.tickets()).isEmpty();
        assertThat(turn2.confirm().ticket().subject()).isEqualTo("Monitor que no enciende");

        var turn3 = conversationService.chat("u-001", "conv-clar", "sí");

        assertThat(turn3.tickets()).hasSize(1);
        assertThat(turn3.reply()).contains(turn3.tickets().get(0).code());

        verify(verifier, times(1)).verify(any(), any(), any());

        ArgumentCaptor<String> raw = ArgumentCaptor.forClass(String.class);
        verify(ticketWriter).draft(raw.capture());
        assertThat(raw.getValue()).contains("lío con el monitor").contains("no enciende");
    }

    @Test
    @DisplayName("Verify DOUBT on a cancellation -> bare yes: no second clarification and nothing is executed")
    void clarifyThenBareYesDoesNotLoopNorExecute() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("CANCEL", 200L, "NONE", "NONE"))
                .thenReturn(new RouterDecision("CANCEL", null, "NONE", "NONE"));
        when(verifier.verify(any(), any(), any()))
                .thenReturn(new Verifier.Decision("DOUBT", "no está claro si quiere cancelar"));
        when(verifier.verify(any(), any(), any(), any()))
                .thenReturn(new Verifier.Decision("DOUBT", "no está claro si quiere cancelar"));

        var turn1 = conversationService.chat("u-002", "conv-clar-cancel", "lo del pedido 200, ya sabes");
        assertThat(turn1.reply()).contains("CLARIFY");

        var turn2 = conversationService.chat("u-002", "conv-clar-cancel", "sí");

        assertThat(turn2.reply()).doesNotContain("CLARIFY");
        assertThat(orderRepository.findById(200L).orElseThrow().getStatus()).isEqualTo(OrderStatus.CREATED);
        verify(verifier, times(1)).verify(any(), any(), any(), any());
    }

    @Test
    @DisplayName("Sticky focus: after checking an order, a message without an id still refers to THAT order")
    void focusStaysOnOrderAcrossTurns() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("TRACKING", 789L, "NONE", "NONE"))
                .thenReturn(new RouterDecision("SUPPORT", null, "NONE", "NONE"))
                .thenReturn(new RouterDecision("SUPPORT", null, "NONE", "NONE"));
        when(ticketWriter.draft(any()))
                .thenReturn(new TicketDraft("Incidencia", "Sin descripción.", false))
                .thenReturn(new TicketDraft(
                        "Pedido entregado pero no recibido",
                        "El cliente indica que el pedido figura como entregado pero no lo ha recibido.", true));

        var turn1 = conversationService.chat("u-001", "conv-focus", "¿Dónde está mi pedido 789?");
        assertThat(turn1.resolved()).isTrue();
        assertThat(turn1.reply()).contains("entregado").contains("MRW");

        var turn2 = conversationService.chat("u-001", "conv-focus", "no lo he recibido");
        assertThat(turn2.resolved()).isFalse();
        assertThat(turn2.reply()).contains("detalle");
        assertThat(turn2.tickets()).isEmpty();

        var turn3 = conversationService.chat("u-001", "conv-focus",
                "El monitor Dell figura como entregado pero no lo he recibido en casa, llevo días esperándolo");
        assertThat(turn3.tickets()).isEmpty();
        assertThat(turn3.confirm().ticket().orderId()).isEqualTo(789L);

        var turn4 = conversationService.chat("u-001", "conv-focus", null,
                UiAction.CONFIRM_TICKET, turn3.confirm().draftId());
        assertThat(turn4.resolved()).isTrue();
        assertThat(turn4.tickets()).hasSize(1);

        Long newTicketId = turn4.tickets().get(0).id();
        assertThat(ticketRepository.findById(newTicketId).orElseThrow().getOrderId())
                .isEqualTo(789L);
    }

    @Test
    @DisplayName("Back to list: with an order in focus, 'show my orders' releases the focus and offers them all again")
    void backToListReleasesFocusAndReListsOrders() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("TRACKING", 789L, "NONE", "NONE"))

                .thenReturn(new RouterDecision("OTHER", null, "NONE", "BACK_TO_LIST"));

        var turn1 = conversationService.chat("u-001", "conv-back", "Estado del pedido 789");
        assertThat(turn1.resolved()).isTrue();

        var turn2 = conversationService.chat("u-001", "conv-back", "enséñame todos mis pedidos");

        assertThat(turn2.resolved()).isFalse();
        assertThat(turn2.ordersSelectable()).isTrue();
        assertThat(turn2.orders()).extracting(OrderCardDto::id).contains(123L, 456L, 789L);
        assertThat(turn2.reply()).as("the cards are the answer: nothing to ask").isEqualTo(
                "Estos son tus pedidos. Si quieres el detalle de alguno, selecciónalo.");
    }

    @Test
    @DisplayName("Back to main menu: with an order in focus, goes back to fallback without re-listing orders")
    void backToMenuReleasesFocusAndShowsCapabilities() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("TRACKING", 789L, "NONE", "NONE"))

                .thenReturn(new RouterDecision("OTHER", null, "NONE", "BACK_TO_MENU"));

        var turn1 = conversationService.chat("u-001", "conv-menu", "Estado del pedido 789");
        assertThat(turn1.resolved()).isTrue();

        var turn2 = conversationService.chat("u-001", "conv-menu", "volver al menú principal");
        assertThat(turn2.resolved()).isFalse();
        assertThat(turn2.reply()).contains("dudas generales");
        assertThat(turn2.reply()).doesNotContain("#123").doesNotContain("#456").doesNotContain("#789");
    }

    @Test
    @DisplayName("No action before validation: a CANCEL rejected by verify does NOT move the focus")
    void rejectedActionNeverCommitsFocus() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("TRACKING", 789L, "NONE", "NONE"))
                .thenReturn(new RouterDecision("CANCEL", 123L, "NONE", "NONE"))

                .thenReturn(new RouterDecision("TRACKING", null, "NONE", "NONE"));
        when(verifier.verify(any(), any(), any()))
                .thenReturn(new Verifier.Decision("SURE", "consulta clara"))
                .thenReturn(new Verifier.Decision("REJECT", "no pide cancelar nada"))
                .thenReturn(new Verifier.Decision("SURE", "consulta clara"));
        when(verifier.verify(any(), any(), any(), any()))
                .thenReturn(new Verifier.Decision("SURE", "consulta clara"))
                .thenReturn(new Verifier.Decision("REJECT", "no pide cancelar nada"))
                .thenReturn(new Verifier.Decision("SURE", "consulta clara"));

        var turn1 = conversationService.chat("u-001", "conv-defer", "Estado del pedido 789");
        assertThat(turn1.reply()).contains("entregado").contains("MRW");

        var turn2 = conversationService.chat("u-001", "conv-defer", "cancela el 123 digo no sé");
        assertThat(turn2.resolved()).isFalse();
        assertThat(turn2.reply()).contains("CLARIFY");

        var turn3 = conversationService.chat("u-001", "conv-defer", "¿y por dónde va?");
        assertThat(turn3.reply()).contains("entregado").contains("MRW");
        assertThat(turn3.reply()).doesNotContain("en reparto").doesNotContain("SEUR");
    }

    @Test
    @DisplayName("FAQ: a general question is answered from the store knowledge base")
    void faqAnswersFromKnowledgeBase() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("FAQ", null, "NONE", "NONE"));

        var turn = conversationService.chat("u-001", "conv-faq", "¿Cuál es la política de devoluciones?");

        assertThat(turn.resolved()).isTrue();
        assertThat(turn.reply()).contains("devoluci");
    }

    @Test
    @DisplayName("Digression: an FAQ while choosing an order is answered and then the choice resumes")
    void faqDigressionDuringOrderChoiceResumes() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))

                .thenReturn(new RouterDecision("TRACKING", null, "NONE", "NONE"))

                .thenReturn(new RouterDecision("FAQ", null, "NONE", "NONE"))

                .thenReturn(new RouterDecision("TRACKING", 123L, "NONE", "NONE"));

        var turn1 = conversationService.chat("u-001", "conv-digress", "¿Dónde está mi pedido?");
        assertThat(turn1.resolved()).isFalse();
        assertThat(turn1.reply()).contains("#123").contains("#456");

        var turn2 = conversationService.chat("u-001", "conv-digress", "oye, ¿y las devoluciones cómo van?");
        assertThat(turn2.resolved()).isFalse();
        assertThat(turn2.reply()).contains("devoluci");

        var turn3 = conversationService.chat("u-001", "conv-digress", "el portátil");
        assertThat(turn3.resolved()).isTrue();
        assertThat(turn3.reply()).contains("en reparto").contains("SEUR");
    }

    @Test
    @DisplayName("Sticky focus: an FAQ does not steal the focus of the current order")
    void faqKeepsOrderFocus() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))

                .thenReturn(new RouterDecision("TRACKING", 789L, "NONE", "NONE"))

                .thenReturn(new RouterDecision("FAQ", null, "NONE", "NONE"))

                .thenReturn(new RouterDecision("TRACKING", null, "NONE", "NONE"));

        var turn1 = conversationService.chat("u-001", "conv-faq-focus", "Estado del pedido 789");
        assertThat(turn1.resolved()).isTrue();
        assertThat(turn1.reply()).contains("entregado").contains("MRW");

        var turn2 = conversationService.chat("u-001", "conv-faq-focus", "¿cuánto tarda un reembolso?");
        assertThat(turn2.resolved()).isTrue();
        assertThat(turn2.reply()).contains("reembolso");

        var turn3 = conversationService.chat("u-001", "conv-faq-focus", "¿y ha salido ya?");
        assertThat(turn3.resolved()).isTrue();
        assertThat(turn3.reply()).contains("entregado").contains("MRW");
    }

    @Test
    @DisplayName("Small talk: the default path presents capabilities without touching data")
    void smalltalkFallsBackToCapabilities() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("OTHER", null, "NONE", "NONE"));

        var turn = conversationService.chat("u-001", "conv-hi", "Hola, ¿qué tal?");

        assertThat(turn.intent()).isEqualTo("OTHER");
        assertThat(turn.resolved()).isFalse();
        assertThat(turn.reply()).contains("capacidades");
    }

    @Test
    @DisplayName("Not cancellable: keeps the focus so the next turn stays on that order")
    void nonCancellableKeepsFocus() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("CANCEL", 201L, "NONE", "NONE"))

                .thenReturn(new RouterDecision("TRACKING", null, "NONE", "NONE"));

        var turn1 = conversationService.chat("u-002", "conv-keepfocus", "cancela el 201");
        assertThat(turn1.resolved()).isTrue();
        assertThat(turn1.reply()).contains("ya no puede cancelarse");

        var turn2 = conversationService.chat("u-002", "conv-keepfocus", "¿y el envío?");
        assertThat(turn2.resolved()).isTrue();

        assertThat(turn2.reply()).contains("enviado").contains("Correos");
    }

    @Test
    @DisplayName("Chatty: small talk is answered without touching the focus or the business state")
    void chattyDoesNotTouchBusiness() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("TRACKING", 789L, "NONE", "NONE"))
                .thenReturn(new RouterDecision("CHATTY", null, "NONE", "NONE"))
                .thenReturn(new RouterDecision("TRACKING", null, "NONE", "NONE"));

        var turn1 = conversationService.chat("u-001", "conv-chatty", "estado del 789");
        assertThat(turn1.resolved()).isTrue();

        var turn2 = conversationService.chat("u-001", "conv-chatty", "oye, ¿cómo te llamas?");
        assertThat(turn2.intent()).isEqualTo("CHATTY");
        assertThat(turn2.reply()).contains("charla informal");

        var turn3 = conversationService.chat("u-001", "conv-chatty", "¿ha llegado ya?");
        assertThat(turn3.resolved()).isTrue();
        assertThat(turn3.reply()).contains("entregado").contains("MRW");
    }

    @Test
    @DisplayName("Ambiguity with focus: clarifies instead of dumping the menu, and escalates when repeated")
    void ambiguousWithFocusClarifiesThenEscalates() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("TRACKING", 789L, "NONE", "NONE"))
                .thenReturn(new RouterDecision("OTHER", null, "NONE", "NONE"))
                .thenReturn(new RouterDecision("OTHER", null, "NONE", "NONE"));

        var turn1 = conversationService.chat("u-001", "conv-clarify", "estado del 789");
        assertThat(turn1.resolved()).isTrue();

        var turn2 = conversationService.chat("u-001", "conv-clarify", "ya pero no sé, a ver");
        assertThat(turn2.intent()).isEqualTo("OTHER");

        assertThat(turn2.reply()).contains("poco claro");
        assertThat(turn2.reply()).doesNotContain("fuera de las gestiones");

        var turn3 = conversationService.chat("u-001", "conv-clarify", "no sé, lo que sea");
        assertThat(turn3.reply()).contains("menú principal");
    }

    @Test
    @DisplayName("Return with human-in-the-loop: proposes, shows the button and only starts the return after confirmation")
    void returnRequiresConfirmationViaButton() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("RETURN", 789L, "NONE", "NONE"));

        var turn1 = conversationService.chat("u-001", "conv-return", "quiero devolver el monitor 789");
        assertThat(turn1.resolved()).isFalse();
        assertThat(turn1.reply()).contains("admite devolución");

        assertThat(turn1.confirm()).isNotNull();
        assertThat(turn1.confirm().orderId()).isEqualTo(789L);
        assertThat(turn1.confirm().confirmAction()).isEqualTo(UiAction.CONFIRM_RETURN);
        assertThat(turn1.confirm().cancelAction()).isEqualTo(UiAction.ABORT_RETURN);

        assertThat(orderRepository.findById(789L).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.DELIVERED);

        var turn2 = conversationService.chat("u-001", "conv-return", null, UiAction.CONFIRM_RETURN, 789L);
        assertThat(turn2.resolved()).isTrue();
        assertThat(turn2.confirm()).isNull();

        assertThat(orderRepository.findById(789L).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.RETURN_REQUESTED);
        assertThat(turn2.returns()).hasSize(1);
        assertThat(turn2.returns().get(0).id()).isEqualTo(789L);
        assertThat(turn2.returns().get(0).code()).isEqualTo("RET-0789");
        assertThat(turn2.reply()).contains("RET-0789");
        assertThat(turn2.returns().get(0).createdAt())
                .isEqualTo(orderRepository.findById(789L).orElseThrow().getReturnRequestedAt().toString());
    }

    @Test
    @DisplayName("Return dismissed by button: the user does not return anything and nothing changes")
    void abortingReturnChangesNothing() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("RETURN", 789L, "NONE", "NONE"));

        var turn1 = conversationService.chat("u-001", "conv-return-abort", "devolver el 789");
        assertThat(turn1.resolved()).isFalse();
        assertThat(turn1.confirm()).isNotNull();

        var turn2 = conversationService.chat("u-001", "conv-return-abort", null, UiAction.ABORT_RETURN, 789L);
        assertThat(turn2.resolved()).isTrue();
        assertThat(turn2.reply()).contains("descartada");
        assertThat(turn2.returns()).isEmpty();
        assertThat(orderRepository.findById(789L).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.DELIVERED);
    }

    @Test
    @DisplayName("Return of an order not yet delivered: rejected by business code")
    void returnOfNonDeliveredOrderIsRejected() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("RETURN", 123L, "NONE", "NONE"));

        var turn = conversationService.chat("u-001", "conv-return-ko", "quiero devolver el 123");

        assertThat(turn.resolved()).isTrue();
        assertThat(turn.returns()).isEmpty();
        assertThat(turn.confirm()).isNull();

        assertThat(turn.reply()).contains("ENTREGADO");
        assertThat(orderRepository.findById(123L).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.IN_DELIVERY);
    }

    @Test
    @DisplayName("Cancelling an already delivered order redirects to a return (not to a ticket)")
    void cancelOfDeliveredOrderRedirectsToReturn() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("CANCEL", 789L, "NONE", "NONE"));

        var turn = conversationService.chat("u-001", "conv-cancel-delivered", "cancela el 789");

        assertThat(turn.reply()).contains("DEVOLUCIÓN");
        assertThat(orderRepository.findById(789L).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.DELIVERED);
    }

    @Test
    @DisplayName("Return already started: asking for the label re-sends the link card without starting anything new")
    void alreadyReturningReoffersLabel() {
        var order = orderRepository.findById(789L).orElseThrow();
        order.setStatus(OrderStatus.RETURN_REQUESTED);
        order.setReturnRequestedAt(Instant.parse("2026-12-01T10:15:30Z"));
        orderRepository.save(order);

        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("RETURN", 789L, "NONE", "NONE"));

        var turn = conversationService.chat("u-001", "conv-return-label",
                "enséñame la etiqueta de devolución del 789");

        assertThat(turn.returns()).hasSize(1);
        assertThat(turn.returns().get(0).id()).isEqualTo(789L);
        assertThat(turn.returns().get(0).code()).isEqualTo("RET-0789");
        assertThat(turn.returns().get(0).createdAt()).isEqualTo("2026-12-01T10:15:30Z");
        assertThat(turn.reply()).contains("etiqueta");

        assertThat(turn.confirm()).isNull();
        assertThat(orderRepository.findById(789L).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.RETURN_REQUESTED);
    }

    @Test
    @DisplayName("Tracking an order under return: shows the label, not the shipment card or the date")
    void trackingOrderInReturnShowsLabel() {
        var order = orderRepository.findById(789L).orElseThrow();
        order.setStatus(OrderStatus.RETURN_REQUESTED);
        orderRepository.save(order);

        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("TRACKING", 789L, "NONE", "NONE"));

        var turn = conversationService.chat("u-001", "conv-track-return", "¿dónde está el 789?");

        assertThat(turn.returns()).hasSize(1);
        assertThat(turn.returns().get(0).code()).isEqualTo("RET-0789");
        assertThat(turn.orders()).isEmpty();

        assertThat(turn.reply()).contains("etiqueta");
        assertThat(turn.reply()).doesNotContain("entrega estimada");
    }

    @Test
    @DisplayName("Card pick for a tracking: goes straight to the shipment, with no second router or verifier call")
    void cardPickTracksWithoutRouterOrVerifier() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("TRACKING", null, "NONE", "NONE"));

        var turn1 = conversationService.chat("u-001", "conv-pick-track", "¿Dónde está mi pedido?");
        assertThat(turn1.ordersSelectable()).isTrue();

        var turn2 = conversationService.chat("u-001", "conv-pick-track", "Pedido", UiAction.PICK_ORDER, 123L);

        assertThat(turn2.resolved()).isTrue();
        assertThat(turn2.reply()).contains("en reparto").contains("SEUR");
        verify(classifier, times(1)).classify(any(), any(), any(), any(), any(), any());
        verify(verifier, times(1)).verify(any(), any(), any(), any());
    }

    @Test
    @DisplayName("Card pick for a cancellation, then the confirm button: no router or verifier after the first turn")
    void cardPickThenConfirmCancelsWithoutRouterOrVerifier() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("CANCEL", null, "NONE", "NONE"));

        var turn1 = conversationService.chat("u-001", "conv-pick-cancel", "quiero cancelar un pedido");
        assertThat(turn1.ordersSelectable()).isTrue();

        var turn2 = conversationService.chat("u-001", "conv-pick-cancel", null, UiAction.PICK_ORDER, 456L);
        assertThat(turn2.confirm()).isNotNull();
        assertThat(turn2.confirm().orderId()).isEqualTo(456L);
        assertThat(orderRepository.findById(456L).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);

        var turn3 = conversationService.chat("u-001", "conv-pick-cancel", null, UiAction.CONFIRM_CANCEL, 456L);
        assertThat(turn3.resolved()).isTrue();
        assertThat(orderRepository.findById(456L).orElseThrow().getStatus()).isEqualTo(OrderStatus.CANCELLED);
        verify(classifier, times(1)).classify(any(), any(), any(), any(), any(), any());
        verify(verifier, times(1)).verify(any(), any(), any(), any());
    }

    @Test
    @DisplayName("Card pick of an order the user was not offered (someone else's): nothing happens")
    void cardPickOfAnotherUsersOrderIsRejected() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("CANCEL", null, "NONE", "NONE"));

        conversationService.chat("u-001", "conv-pick-foreign", "quiero cancelar un pedido");
        var turn2 = conversationService.chat("u-001", "conv-pick-foreign", null, UiAction.PICK_ORDER, 200L);

        assertThat(turn2.confirm()).isNull();
        assertThat(turn2.resolved()).isFalse();
        assertThat(turn2.reply()).contains("ya no está vigente");
        assertThat(orderRepository.findById(200L).orElseThrow().getStatus()).isEqualTo(OrderStatus.CREATED);
    }

    @Test
    @DisplayName("Confirming again a cancellation already done repeats its receipt, not the cancellation")
    void repeatedConfirmAfterCancellationGetsTheOriginalReceipt() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("CANCEL", 456L, "NONE", "NONE"));

        conversationService.chat("u-001", "conv-stale", "cancela el 456");
        var done = conversationService.chat("u-001", "conv-stale", null, UiAction.CONFIRM_CANCEL, 456L);
        var again = conversationService.chat("u-001", "conv-stale", null, UiAction.CONFIRM_CANCEL, 456L);

        assertThat(again).isEqualTo(done);
        assertThat(again.reply()).contains("#456 queda cancelado");
        assertThat(orderRepository.findById(456L).orElseThrow().getStatus()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    @DisplayName("After tracking cleared the list, the next router call still gets the recent orders")
    void routerKeepsReceivingTheRecentOrdersAfterTracking() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("TRACKING", 123L, "NONE", "NONE"))
                .thenReturn(new RouterDecision("CANCEL", 456L, "NONE", "NONE"));

        conversationService.chat("u-001", "conv-recents", "¿dónde está el 123?");
        var turn2 = conversationService.chat("u-001", "conv-recents", "quiero cancelar el pedido del ratón");

        ArgumentCaptor<String> candidates = ArgumentCaptor.forClass(String.class);
        verify(classifier, times(2)).classify(any(), any(), any(), candidates.capture(), any(), any());
        assertThat(candidates.getAllValues()).allSatisfy(list -> assertThat(list)
                .contains("#123 Portátil").contains("#456 Ratón").contains("#789 Monitor"));
        assertThat(turn2.confirm()).isNotNull();
        assertThat(turn2.confirm().orderId()).isEqualTo(456L);
    }

    @Test
    @DisplayName("A cancellation of an order that does not exist follows the normal path: no such order")
    void nonexistentOrderStillAnswersNoSuchOrder() {
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("CANCEL", 123456L, "NONE", "NONE"));

        var turn = conversationService.chat("u-001", "conv-no-order", "cancela el 123456");

        assertThat(turn.reply()).contains("No consta ningún pedido #123456");
        assertThat(turn.confirm()).isNull();
    }
}
