package io.github.mikel0ne.l1copilot.agent;

import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.model.chat.ChatModel;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier.RouterDecision;
import io.github.mikel0ne.l1copilot.agent.llm.Responder;
import io.github.mikel0ne.l1copilot.agent.llm.ResponderInput;
import io.github.mikel0ne.l1copilot.agent.llm.TicketWriter;
import io.github.mikel0ne.l1copilot.agent.llm.TicketWriter.TicketDraft;
import io.github.mikel0ne.l1copilot.agent.llm.Verifier;
import io.github.mikel0ne.l1copilot.domain.OrderStatus;
import io.github.mikel0ne.l1copilot.domain.repository.OrderRepository;
import io.github.mikel0ne.l1copilot.domain.repository.TicketRepository;
import io.github.mikel0ne.l1copilot.dto.ConfirmActionDto;
import io.github.mikel0ne.l1copilot.dto.OrderCardDto;
import io.github.mikel0ne.l1copilot.service.ConversationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = {
        "langchain4j.gemini.api-key=test-key",
        "copilot.safety-judge.enabled=false",
        "copilot.order-cache.ttl=0"})
@Transactional
class PendingStepFlowTest {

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
    void stubModels() {
        when(responder.write(any()))
                .thenAnswer(inv -> "ECHO[" + inv.<ResponderInput>getArgument(0).toolResult() + "]");
        when(verifier.verify(any(), any(), any())).thenReturn(new Verifier.Decision("SURE", ""));
        when(verifier.verify(any(), any(), any(), any())).thenReturn(new Verifier.Decision("SURE", ""));
        when(ticketWriter.draft(any())).thenReturn(new TicketDraft("Portátil que no enciende", "No enciende.", true));
    }

    private void routerAnswers(RouterDecision first, RouterDecision... next) {
        when(classifier.classify(any(), any(), any(), any(), any(), any())).thenReturn(first, next);
    }

    private static RouterDecision decision(String intent, Long orderId) {
        return new RouterDecision(intent, orderId, "NONE", "NONE");
    }

    @Test
    @DisplayName("Text alone never creates a ticket, however detailed it is")
    void textAloneNeverCreatesATicket() {
        routerAnswers(decision("SUPPORT", null));
        int before = tickets.findByUserIdOrderByCreatedAtDesc(USER).size();

        conversation.chat(USER, "p-text", "No funciona");
        conversation.chat(USER, "p-text", PROBLEM);
        conversation.chat(USER, "p-text", PROBLEM);

        assertThat(tickets.findByUserIdOrderByCreatedAtDesc(USER)).hasSize(before);
    }

    @Test
    @DisplayName("Picking the order of an incident keeps the problem the customer had already described")
    void pickingTheOrderKeepsTheDescription() {
        routerAnswers(new RouterDecision("SUPPORT", null, "NONE", "NONE", true));

        conversation.chat(USER, "p-pick", PROBLEM);
        conversation.chat(USER, "p-pick", null, UiAction.PICK_ORDER, 123L);

        ArgumentCaptor<String> verified = ArgumentCaptor.forClass(String.class);
        verify(verifier).verify(verified.capture(), any(), any());
        assertThat(verified.getValue()).isEqualTo(PROBLEM);
        ArgumentCaptor<String> raw = ArgumentCaptor.forClass(String.class);
        verify(ticketWriter).draft(raw.capture());
        assertThat(raw.getValue()).isEqualTo(PROBLEM);
    }

    @Test
    @DisplayName("A rejected action while choosing an order offers the same selectable list again")
    void rejectedActionShowsTheListAgain() {
        routerAnswers(decision("CANCEL", null));

        var listed = conversation.chat(USER, "p-list", "quiero cancelar un pedido");
        var rejected = conversation.chat(USER, "p-list", null, UiAction.CONFIRM_CANCEL, 456L);

        assertThat(listed.orders()).hasSizeGreaterThan(1);
        assertThat(rejected.ordersSelectable()).isTrue();
        assertThat(rejected.orders()).extracting(OrderCardDto::id)
                .containsExactlyElementsOf(listed.orders().stream().map(OrderCardDto::id).toList());
    }

    @Test
    @DisplayName("The verifier is told what the list was offered for, not the intent of the new message")
    void stageCarriesTheIntentOfTheOffer() {
        routerAnswers(decision("TRACKING", null), decision("CANCEL", 456L));

        conversation.chat(USER, "p-stage", "¿dónde está mi pedido?");
        conversation.chat(USER, "p-stage", "cancela el 456");

        assertThat(lastStage()).isEqualTo(Verifier.Stage.orderChoice("TRACKING"));
    }

    @Test
    @DisplayName("An order named after the choice is over is not presented to the verifier as a choice")
    void noChoiceStageOnceTheChoiceIsOver() {
        routerAnswers(new RouterDecision("SUPPORT", null, "NONE", "NONE", true),
                new RouterDecision("SUPPORT", 123L, "NONE", "NONE", true), decision("CANCEL", 456L));

        conversation.chat(USER, "p-over", "tengo un problema");
        conversation.chat(USER, "p-over", "el portátil");
        conversation.chat(USER, "p-over", "mejor cancela el 456");

        assertThat(lastStage()).isEqualTo(Verifier.Stage.NONE);
    }

    @Test
    @DisplayName("Invisible characters never reach the router")
    void invisibleCharactersAreRemoved() {
        routerAnswers(decision("OTHER", null));

        conversation.chat(USER, "p-invisible", "ho\u200Bla\uDB40\uDC63\uDB40\uDC61\uDB40\uDC6E\u202E");

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(classifier).classify(message.capture(), any(), any(), any(), any(), any());
        assertThat(message.getValue()).isEqualTo("hola");
    }

    @Test
    @DisplayName("The button creates exactly the ticket the card showed, on the order the card named")
    void theButtonCreatesTheTicketShown() {
        var card = draftCard("p-button");

        var confirmed = conversation.chat(USER, "p-button", null, UiAction.CONFIRM_TICKET, card.draftId());

        assertThat(confirmed.tickets()).hasSize(1);
        var stored = tickets.findById(confirmed.tickets().get(0).id()).orElseThrow();
        assertThat(stored.getSubject()).isEqualTo(card.ticket().subject());
        assertThat(stored.getDescription()).isEqualTo(card.ticket().description());
        assertThat(stored.getOrderId()).isEqualTo(card.ticket().orderId()).isEqualTo(123L);
        verify(ticketWriter, times(1)).draft(any());
    }

    @Test
    @DisplayName("A bare yes over the card creates it, whatever the router model says; afterwards it creates nothing more")
    void aBareYesCreatesItOnce() {
        draftCard("p-yes");
        routerAnswers(decision("OTHER", null));
        int before = ticketCount();

        conversation.chat(USER, "p-yes", "sí");
        conversation.chat(USER, "p-yes", "sí");

        assertThat(ticketCount()).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("More text over the card amends the draft: a new card is shown and the old button no longer works")
    void moreTextAmendsTheDraft() {
        var first = draftCard("p-amend");
        int before = ticketCount();
        routerAnswers(new RouterDecision("SUPPORT", null, "YES", "NONE", true));

        var second = conversation.chat(USER, "p-amend", "y además el cargador hace ruido").confirm();
        var stale = conversation.chat(USER, "p-amend", null, UiAction.CONFIRM_TICKET, first.draftId());

        assertThat(second.draftId()).isNotEqualTo(first.draftId());
        ArgumentCaptor<String> raw = ArgumentCaptor.forClass(String.class);
        verify(ticketWriter, times(2)).draft(raw.capture());
        assertThat(raw.getValue()).contains(PROBLEM).contains("cargador");
        assertThat(stale.confirm().draftId()).isEqualTo(second.draftId());
        assertThat(ticketCount()).isEqualTo(before);
    }

    @Test
    @DisplayName("Discarding the card, or asking for something else, creates nothing and leaves nothing to confirm")
    void discardingCreatesNothing() {
        var discarded = draftCard("p-discard");
        var abandoned = draftCard("p-abandon");
        int before = ticketCount();

        conversation.chat(USER, "p-discard", null, UiAction.ABORT_TICKET, discarded.draftId());
        conversation.chat(USER, "p-discard", null, UiAction.CONFIRM_TICKET, discarded.draftId());
        routerAnswers(decision("TRACKING", null));
        conversation.chat(USER, "p-abandon", "déjalo, ¿dónde está mi pedido?");
        conversation.chat(USER, "p-abandon", null, UiAction.CONFIRM_TICKET, abandoned.draftId());

        assertThat(ticketCount()).isEqualTo(before);
    }

    @Test
    @DisplayName("A policy question in the middle keeps the draft, which can still be confirmed")
    void digressionKeepsTheDraft() {
        draftCard("p-faq");
        int before = ticketCount();
        routerAnswers(decision("FAQ", null));

        conversation.chat(USER, "p-faq", "¿qué garantía tienen los portátiles?");
        conversation.chat(USER, "p-faq", "vale");

        assertThat(ticketCount()).isEqualTo(before + 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAQ", "CHATTY"})
    @DisplayName("A side question shows the pending confirmation card again, and its button still works")
    void aSideQuestionShowsTheCardAgain(String digression) {
        String id = "p-side-" + digression;
        routerAnswers(decision("CANCEL", 456L), decision(digression, null));
        when(chattyResponder.write(any())).thenReturn("charla");
        var offered = conversation.chat(USER, id, "cancela el pedido 456").confirm();

        var side = conversation.chat(USER, id, "¿cuánto tarda un reembolso?");
        assertThat(side.confirm()).isNotNull().isEqualTo(offered);

        conversation.chat(USER, id, null, UiAction.CONFIRM_CANCEL, 456L);
        assertThat(orders.findById(456L).orElseThrow().getStatus()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    @DisplayName("A side question while choosing an order shows the same selectable list again")
    void aSideQuestionShowsTheListAgain() {
        routerAnswers(decision("CANCEL", null), decision("FAQ", null));
        var listed = conversation.chat(USER, "p-side-list", "quiero cancelar un pedido");

        var side = conversation.chat(USER, "p-side-list", "¿cuánto tarda un reembolso?");

        assertThat(side.ordersSelectable()).isTrue();
        assertThat(side.orders()).isEqualTo(listed.orders());
    }

    @Test
    @DisplayName("The router reads the drafted incident as TICKET_INFO, so its measured prompt does not change")
    void theRouterNeverSeesTheNewState() {
        draftCard("p-router");
        conversation.chat(USER, "p-router", "añade que también pita");

        ArgumentCaptor<String> awaiting = ArgumentCaptor.forClass(String.class);
        verify(classifier, atLeastOnce()).classify(any(), any(), awaiting.capture(), any(), any(), any());
        assertThat(awaiting.getValue()).isEqualTo("TICKET_INFO");
    }

    @Test
    @DisplayName("Accepting an unsure action keeps the order it was about: the card for it comes next, not the list")
    void acceptingAnUnsureActionKeepsItsOrder() {
        clarifyCancellationOf456("p-clarify");

        var accepted = conversation.chat(USER, "p-clarify", "sí");

        assertThat(accepted.confirm()).isNotNull();
        assertThat(accepted.confirm().orderId()).isEqualTo(456L);
        assertThat(orders.findById(456L).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
    }

    @Test
    @DisplayName("Naming another order while accepting wins over the one the question was about")
    void namingAnotherOrderWins() {
        clarifyCancellationOf456("p-other");
        routerAnswers(decision("CANCEL", 123L));

        var answered = conversation.chat(USER, "p-other", "sí, pero el 123");

        assertThat(answered.reply()).contains("ThinkPad").doesNotContain("Logitech");
    }

    @Test
    @DisplayName("Ignoring the question forgets the order: a later request without one asks which")
    void ignoringTheQuestionForgetsTheOrder() {
        clarifyCancellationOf456("p-forget");
        routerAnswers(decision("FAQ", null), decision("CANCEL", null));
        when(verifier.verify(any(), any(), any(), any())).thenReturn(new Verifier.Decision("SURE", ""));

        conversation.chat(USER, "p-forget", "¿cuánto tarda un envío?");
        var later = conversation.chat(USER, "p-forget", "quiero cancelar un pedido");

        assertThat(later.confirm()).isNull();
        assertThat(later.ordersSelectable()).isTrue();
    }

    @Test
    @DisplayName("A message the router does not understand keeps the drafted ticket on screen, still confirmable")
    void anUnclearMessageKeepsTheDraft() {
        var card = draftCard("p-unclear");
        routerAnswers(decision("OTHER", null));

        var unclear = conversation.chat(USER, "p-unclear", "sí, créala");
        assertThat(unclear.confirm()).isEqualTo(card);

        var confirmed = conversation.chat(USER, "p-unclear", null, UiAction.CONFIRM_TICKET, card.draftId());
        assertThat(confirmed.tickets()).hasSize(1);
    }

    @Test
    @DisplayName("A refusal over the card discards it even when the router cannot name the request")
    void anUnclearRefusalDiscardsTheDraft() {
        draftCard("p-refuse");
        routerAnswers(new RouterDecision("OTHER", null, "NO", "NONE"));

        var refused = conversation.chat(USER, "p-refuse", "qué va, para nada");

        assertThat(refused.confirm()).isNull();
        assertThat(refused.reply()).contains("ha descartado el borrador de incidencia");
    }

    private void clarifyCancellationOf456(String conversationId) {
        routerAnswers(decision("CANCEL", 456L));
        when(verifier.verify(any(), any(), any(), any())).thenReturn(new Verifier.Decision("DOUBT", ""));
        assertThat(conversation.chat(USER, conversationId, "el ratón igual ya no me hace falta").confirm()).isNull();
    }

    private ConfirmActionDto draftCard(String conversationId) {
        routerAnswers(new RouterDecision("SUPPORT", 123L, "NONE", "NONE", true));
        return conversation.chat(USER, conversationId, PROBLEM).confirm();
    }

    private int ticketCount() {
        return tickets.findByUserIdOrderByCreatedAtDesc(USER).size();
    }

    private Verifier.Stage lastStage() {
        ArgumentCaptor<Verifier.Stage> stage = ArgumentCaptor.forClass(Verifier.Stage.class);
        verify(verifier, atLeastOnce()).verify(any(), any(), any(), stage.capture());
        return stage.getValue();
    }

    private void responderFails() {
        doThrow(new InternalServerException("503")).when(responder).write(any());
    }

    @Test
    @DisplayName("With the Responder down the card is still shown, so what a later yes confirms has been seen")
    void theCardSurvivesTheResponder() {
        routerAnswers(decision("CANCEL", 456L), decision("SUPPORT", 123L));
        responderFails();

        var cancel = conversation.chat(USER, "p-down-cancel", "cancela el pedido 456");
        var ticket = conversation.chat(USER, "p-down-ticket", PROBLEM);

        assertThat(cancel.confirm().orderId()).isEqualTo(456L);
        assertThat(cancel.reply()).contains("Todavía no se ha ejecutado nada", "#456");
        assertThat(ticket.confirm().ticket()).isNotNull();
        assertThat(ticket.reply()).contains("todavía no se ha abierto");
    }

    @Test
    @DisplayName("Without a card to show, a Responder failure is still an unavailable model")
    void withoutACardTheFailureIsReported() {
        routerAnswers(decision("OTHER", null));
        responderFails();

        assertThatThrownBy(() -> conversation.chat(USER, "p-down-none", "hola"))
                .isInstanceOf(ConversationService.LlmUnavailableException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DOUBT", "REJECT"})
    @DisplayName("Asking about a possible incident closes the cancellation that was pending: a later yes cancels nothing")
    void anUnsureIncidentClosesThePendingCancellation(String verdict) {
        String id = "p-unsure-" + verdict;
        routerAnswers(decision("CANCEL", 456L), decision("SUPPORT", null), new RouterDecision("CANCEL", null, "YES", "NONE"));
        when(verifier.verify(any(), any(), any())).thenReturn(new Verifier.Decision(verdict, ""));

        assertThat(conversation.chat(USER, id, "cancela el pedido 456").confirm()).isNotNull();
        conversation.chat(USER, id, "es que llegó roto");
        conversation.chat(USER, id, "sí");

        assertThat(orders.findById(456L).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
    }

    @Test
    @DisplayName("Asking for the list instead of accepting an offer shows the list, not the card of the offer")
    void navigatingAwayDeclinesTheOffer() {
        clarifyCancellationOf456("p-navigate");
        routerAnswers(new RouterDecision("CANCEL", null, "NONE", "BACK_TO_LIST"));

        var listed = conversation.chat(USER, "p-navigate", "no, enséñame la lista");

        assertThat(listed.confirm()).isNull();
        assertThat(listed.ordersSelectable()).isTrue();
    }

    @Test
    @DisplayName("With a card pending the router still sees the customer's orders, so it can tell which one is named")
    void aPendingCardKeepsTheOrdersInSight() {
        routerAnswers(decision("CANCEL", 456L), decision("RETURN", 789L));

        conversation.chat(USER, "p-sight", "cancela el ratón");
        conversation.chat(USER, "p-sight", "no, espera, mejor devuélveme el monitor");

        ArgumentCaptor<String> listed = ArgumentCaptor.forClass(String.class);
        verify(classifier, times(2)).classify(any(), any(), any(), listed.capture(), any(), any());
        assertThat(listed.getAllValues().get(1)).contains("#456").contains("#789 Monitor");
    }

    @Test
    @DisplayName("Refusing the card while asking for something on another order moves on to that order")
    void refusingTheCardForAnotherOrderFollowsTheNewOne() {
        routerAnswers(decision("CANCEL", 456L), new RouterDecision("RETURN", 789L, "NO", "NONE"));

        conversation.chat(USER, "p-switch", "cancela el ratón");
        var switched = conversation.chat(USER, "p-switch", "no, espera, mejor devuélveme el monitor");
        var stale = conversation.chat(USER, "p-switch", null, UiAction.CONFIRM_CANCEL, 456L);

        assertThat(switched.confirm().confirmAction()).isEqualTo(UiAction.CONFIRM_RETURN);
        assertThat(switched.confirm().orderId()).isEqualTo(789L);
        assertThat(stale.resolved()).isFalse();
        assertThat(orders.findById(456L).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
    }

    @Test
    @DisplayName("Refusing the card to cancel another order shows the card of the other one")
    void refusingTheCardToCancelAnotherOrder() {
        routerAnswers(decision("CANCEL", 200L), new RouterDecision("CANCEL", 202L, "NO", "NONE"));

        conversation.chat("u-002", "p-other", "cancela el 200");
        var other = conversation.chat("u-002", "p-other", "no, ese no, cancela el 202");

        assertThat(other.confirm().confirmAction()).isEqualTo(UiAction.CONFIRM_CANCEL);
        assertThat(other.confirm().orderId()).isEqualTo(202L);
    }

    @Test
    @DisplayName("A plain refusal still closes the pending card")
    void aPlainRefusalClosesTheCard() {
        routerAnswers(decision("CANCEL", 456L), new RouterDecision("CANCEL", 456L, "NO", "NONE"));

        conversation.chat(USER, "p-refusal", "cancela el ratón");
        var refused = conversation.chat(USER, "p-refusal", "mejor no, déjalo");

        assertThat(refused.confirm()).isNull();
        assertThat(refused.resolved()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"CANCEL", "RETURN"})
    @DisplayName("A doubtful action without an order asks which one with the list, and executes nothing")
    void aDoubtfulActionWithoutAnOrderShowsTheList(String action) {
        routerAnswers(decision(action, null));
        when(verifier.verify(any(), any(), any(), any())).thenReturn(new Verifier.Decision("DOUBT", ""));

        var asked = conversation.chat(USER, "p-doubt-" + action, "quiero cancelar una cosa que compré");
        var picked = conversation.chat(USER, "p-doubt-" + action, null, UiAction.PICK_ORDER, 456L);

        assertThat(asked.ordersSelectable()).isTrue();
        assertThat(asked.orders()).hasSizeGreaterThan(1);
        assertThat(picked.confirm() != null).isEqualTo(action.equals("CANCEL"));
        assertThat(orders.findById(456L).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
    }
}
