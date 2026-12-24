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

            if (hasEnoughDetail(ticketDraft)) {
                return proposeTicket(state, ticketDraft);
            }
            return Map.of(
                    SupportState.TICKET_DRAFT, ticketDraft,
                    SupportState.AWAITING, Awaiting.TICKET_INFO.name(),
                    SupportState.TOOL_RESULT, "El usuario quiere CONFIRMAR que se abra una incidencia. Confirma "
                            + "que vas a gestionarlo y pídele que describa con detalle el problema "
                            + "para poder registrar la incidencia correctamente.");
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
        if (!hasEnoughDetail(rawDescription)) {
            return Map.of(
                    SupportState.TICKET_DRAFT, rawDescription,
                    SupportState.AWAITING, Awaiting.TICKET_INFO.name(),
                    SupportState.TOOL_RESULT, "La descripción del problema sigue siendo demasiado breve. "
                            + "Hay que pedir al usuario más detalle para poder abrir la incidencia.");
        }
        return proposeTicket(state, rawDescription);
    }

    // What the card shows is what gets stored on confirmation, so the draft is kept instead of being written again.
    private Map<String, Object> proposeTicket(SupportState state, String rawDescription) {
        Long orderId = state.orderId()
                .filter(id -> orderService.findOrder(id, state.userId()).isPresent())
                .orElse(null);
        TicketDraft draft = writeDraft(rawDescription);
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

    private TicketDraft writeDraft(String rawDescription) {
        try {
            TicketDraft draft = ticketWriter.draft(PromptData.customerText(rawDescription));
            if (draft != null && hasText(draft.subject()) && hasText(draft.description())) {
                return new TicketDraft(
                        clip(draft.subject().trim().replaceAll("\\s+", " "), SUBJECT_MAX_LENGTH),
                        clip(draft.description().trim(), DESCRIPTION_MAX_LENGTH));
            }
            log.warn("TicketWriter returned an incomplete draft; using the raw text");
        } catch (RuntimeException e) {
            log.warn("TicketWriter failed to draft the ticket; using the raw text", e);
        }
        return new TicketDraft(subjectFrom(rawDescription), clip(rawDescription, DESCRIPTION_MAX_LENGTH));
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
