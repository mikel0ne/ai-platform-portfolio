package io.github.mikel0ne.l1copilot.agent.node;

import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.Intent;
import io.github.mikel0ne.l1copilot.agent.SupportRouting;
import io.github.mikel0ne.l1copilot.agent.ExecutedAction;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.UiAction;
import io.github.mikel0ne.l1copilot.agent.Verdict;
import io.github.mikel0ne.l1copilot.agent.llm.PromptData;
import io.github.mikel0ne.l1copilot.agent.llm.TicketWriter;
import io.github.mikel0ne.l1copilot.agent.llm.TicketWriter.TicketDraft;
import io.github.mikel0ne.l1copilot.agent.llm.Verifier;
import io.github.mikel0ne.l1copilot.dto.TicketCardDto;
import io.github.mikel0ne.l1copilot.dto.TicketPreviewDto;
import io.github.mikel0ne.l1copilot.dto.result.TicketCreated;
import io.github.mikel0ne.l1copilot.service.OrderService;
import io.github.mikel0ne.l1copilot.service.TicketService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.bsc.langgraph4j.state.AgentState;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Component
@RequiredArgsConstructor
@Slf4j
public class SupportNode implements NodeAction<SupportState> {

    static final int MIN_DETAIL_LENGTH = 60;
    private static final int SUBJECT_MAX_LENGTH = 120;
    private static final int DESCRIPTION_MAX_LENGTH = 2000;

    private final TicketService ticketService;
    private final OrderService orderService;
    private final TicketWriter ticketWriter;
    private final Verifier verifier;

    @Override
    public Map<String, Object> apply(SupportState state) {
        Awaiting awaiting = state.awaiting();
        String message = describedProblem(state);
        log.debug("---SUPPORT--- awaiting={} confirmation={} draftLength={}",
                awaiting, state.confirmation(), state.ticketDraft().length());

        if (awaiting == Awaiting.TICKET_CONFIRM) {
            switch (state.confirmation()) {
                case YES -> {
                    return createTicket(state);
                }
                case NO -> {
                    return discardDraft();
                }
                default -> log.debug("---SUPPORT--- the text amends the draft instead of confirming it");
            }
        }

        if (!awaiting.preparingTicket() && state.ticketDraft().isBlank()) {
            String ticketDraft = message;
            String focus = state.orderId().map(id -> "#" + id).orElse("(ninguno)");
            Verifier.Decision decision = verifier.verify(message, Intent.SUPPORT.name(), focus);
            Verdict verdict = Verdict.fromLlm(decision.verdict());
            log.debug("---SUPPORT--- verify verdict={} reason={}", verdict, decision.reason());

            if (!SupportRouting.proceedsAfterVerify(verdict, Intent.SUPPORT)) {
                String clarifyResult = verdict == Verdict.REJECT
                        ? "CLARIFY: el sistema no interpreta esto como una petición de incidencia. "
                          + "Pregunta con naturalidad qué necesita el usuario, ofreciendo las "
                          + "alternativas más probables primero."
                        : "CLARIFY: no está claro si el usuario quiere abrir una incidencia. "
                          + "Pregunta de forma directa y breve sin asumir nada.";
                // The customer has moved on from whatever was pending: a card left behind could be confirmed by the next "sí".
                return verdict == Verdict.REJECT
                        ? Map.of(SupportState.TOOL_RESULT, clarifyResult, SupportState.AWAITING, Awaiting.NOTHING.name())
                        : Map.of(SupportState.TICKET_DRAFT, ticketDraft, SupportState.TOOL_RESULT, clarifyResult,
                                SupportState.AWAITING, Awaiting.NOTHING.name(), SupportState.OFFERED_INTENT, Intent.SUPPORT.name());
            }

            return collectOrPropose(state, ticketDraft);
        }

        String rawDescription = state.ticketDraft().isBlank()
                ? message
                : state.ticketDraft() + "\n" + message;
        return collectOrPropose(state, rawDescription);
    }

    // While choosing an order the problem was told in an earlier turn; a click adds nothing to it, a typed choice may.
    private static String describedProblem(SupportState state) {
        String message = state.userMessage().trim();
        return state.choiceFor()
                .filter(request -> request == Intent.SUPPORT)
                .flatMap(request -> state.supportRequest())
                .map(problem -> state.action().isPresent() ? problem : problem + "\n" + message)
                .orElse(message);
    }

    private static boolean hasEnoughDetail(String description) {
        return description.strip().length() >= MIN_DETAIL_LENGTH;
    }

    private Map<String, Object> collectOrPropose(SupportState state, String rawDescription) {
        Optional<TicketDraft> written = askWriter(rawDescription);
        boolean described = written.map(TicketDraft::problemDescribed)
                .orElseGet(() -> hasEnoughDetail(rawDescription));
        // A card already on screen stays: what is added to it never takes it away.
        if (!described && state.awaiting() != Awaiting.TICKET_CONFIRM) {
            return askForDetail(state, rawDescription);
        }
        return proposeTicket(state, rawDescription, toCard(written, rawDescription));
    }

    private Map<String, Object> askForDetail(SupportState state, String rawDescription) {
        String request = state.awaiting() == Awaiting.TICKET_INFO
                ? "El usuario sigue sin contar qué ha pasado, así que no se ha creado ninguna incidencia. "
                  + "Explícale que la va a leer una persona de soporte y que, sin saber con qué pedido o producto "
                  + "es y qué ha ocurrido, no podrá hacer nada con ella. Pídele esas dos cosas con un ejemplo, como "
                  + "«el teclado llegó con dos teclas rotas»."
                : "Todavía no se ha creado ninguna incidencia. La va a leer una persona de soporte, que necesita "
                  + "saber con qué pedido o producto es el problema y qué ha ocurrido. Pide al usuario que lo "
                  + "cuente con detalle.";
        return Map.of(
                SupportState.TICKET_DRAFT, rawDescription,
                SupportState.AWAITING, Awaiting.TICKET_INFO.name(),
                SupportState.TOOL_RESULT, request
                        + " No digas que le pasas con un agente ni que alguien va a atenderle ahora.");
    }

    // What the card shows is what gets stored on confirmation, so the draft is kept instead of being written again.
    private Map<String, Object> proposeTicket(SupportState state, String rawDescription, TicketDraft draft) {
        Long orderId = state.orderId()
                .filter(id -> orderService.findOrder(id, state.userId()).isPresent())
                .orElse(null);
        return Map.of(
                SupportState.TICKET_DRAFT, rawDescription,
                SupportState.TICKET_PREVIEW, new TicketPreviewDto(draft.subject(), draft.description(), orderId),
                SupportState.TICKET_PREVIEW_ID, state.ticketPreviewId() + 1,
                SupportState.TICKET_DRAFT_KEY, UUID.randomUUID().toString(),
                SupportState.PENDING_TICKET, true,
                SupportState.AWAITING, Awaiting.TICKET_CONFIRM.name(),
                SupportState.TOOL_RESULT, "El borrador de la incidencia está listo y la interfaz lo muestra justo "
                        + "debajo, con un botón para CONFIRMAR y otro para descartarlo. Todavía no se ha creado "
                        + "ninguna incidencia ni la ha recibido nadie. Pide al usuario que lo revise y lo confirme; "
                        + "si falta algo, puede escribirlo y el borrador se actualiza.");
    }

    private Map<String, Object> discardDraft() {
        return Map.of(
                SupportState.TOOL_RESULT, "El usuario ha descartado el borrador de incidencia. No se ha creado nada.",
                SupportState.RESOLVED, true,
                SupportState.AWAITING, Awaiting.NOTHING.name(),
                SupportState.TICKET_DRAFT, AgentState.MARK_FOR_REMOVAL,
                SupportState.TICKET_PREVIEW, AgentState.MARK_FOR_REMOVAL);
    }

    private Map<String, Object> createTicket(SupportState state) {
        TicketPreviewDto preview = state.ticketPreview()
                .orElseThrow(() -> new IllegalStateException("ticket confirmed without a stored draft"));

        Map<String, Object> updates = new HashMap<>();
        TicketCreated ticket = ticketService.createTicket(
                state.ticketDraftKey().orElseThrow(() -> new IllegalStateException("ticket confirmed without a draft key")),
                state.userId(), preview.orderId(), preview.subject(), preview.description());

        String code = TicketCardDto.code(ticket.ticketId());
        TicketCardDto card = new TicketCardDto(ticket.ticketId(), code, ticket.subject(), ticket.status(),
                ticket.createdAt().toString());

        updates.put(SupportState.TOOL_RESULT, String.format(
                "Ticket de soporte %s creado ('%s', estado %s). Un agente humano contactará con el "
                + "usuario. La interfaz muestra debajo un enlace al ticket que el usuario puede "
                + "abrir para ver el detalle.", code, ticket.subject(), ticket.status()));
        String receipt = Receipts.ticketCreated(code, state.treatment());
        updates.put(SupportState.RECEIPT, receipt);
        updates.put(SupportState.TICKET_CARDS, List.of(card));
        updates.put(SupportState.LAST_EXECUTED, new ExecutedAction(
                UiAction.CONFIRM_TICKET, state.ticketPreviewId(), receipt, List.of(card), List.of()));
        updates.put(SupportState.RESOLVED, true);
        updates.put(SupportState.AWAITING, Awaiting.NOTHING.name());
        updates.put(SupportState.TICKET_DRAFT, "");
        updates.put(SupportState.TICKET_PREVIEW, AgentState.MARK_FOR_REMOVAL);

        updates.put(SupportState.ORDER_ID, AgentState.MARK_FOR_REMOVAL);
        updates.put(SupportState.CANDIDATES, AgentState.MARK_FOR_REMOVAL);
        return updates;
    }

    private Optional<TicketDraft> askWriter(String rawDescription) {
        try {
            return Optional.ofNullable(ticketWriter.draft(PromptData.customerText(rawDescription)));
        } catch (RuntimeException e) {
            log.warn("TicketWriter failed to draft the ticket; using the raw text", e);
            return Optional.empty();
        }
    }

    private TicketDraft toCard(Optional<TicketDraft> written, String rawDescription) {
        Optional<TicketDraft> complete = written.filter(draft -> hasText(draft.subject()) && hasText(draft.description()));
        if (complete.isEmpty()) {
            log.warn("No complete draft from TicketWriter; the card shows the raw text");
        }
        return complete
                .map(draft -> new TicketDraft(
                        clip(draft.subject().trim().replaceAll("\\s+", " "), SUBJECT_MAX_LENGTH),
                        clip(draft.description().trim(), DESCRIPTION_MAX_LENGTH),
                        draft.problemDescribed()))
                .orElseGet(() -> new TicketDraft(subjectFrom(rawDescription),
                        clip(rawDescription, DESCRIPTION_MAX_LENGTH), null));
    }

    private String subjectFrom(String description) {
        String firstLine = description.lines().findFirst().orElse("Incidencia").trim();
        return clip(firstLine, SUBJECT_MAX_LENGTH);
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    private static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
