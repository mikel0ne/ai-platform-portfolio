package io.github.mikel0ne.l1copilot.agent;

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
import io.github.mikel0ne.l1copilot.dto.result.TicketCreated;
import io.github.mikel0ne.l1copilot.service.OrderService;
import io.github.mikel0ne.l1copilot.service.TicketService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.when;

// Commits for real, so the in-memory database is thrown away with its context.
@SpringBootTest(properties = {
        "langchain4j.gemini.api-key=test-key",
        "copilot.safety-judge.enabled=false",
        "copilot.order-cache.ttl=0",
        "spring.datasource.url=jdbc:h2:mem:parallel;DB_CLOSE_DELAY=-1"})
@DirtiesContext
class ParallelConfirmationTest {

    private static final int CLICKS = 12;
    private static final String USER = "u-001";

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

    @Autowired
    private OrderService orderService;

    @Autowired
    private TicketService ticketService;

    @Test
    @DisplayName("Many clicks at once on the same ticket card create exactly one ticket")
    void oneTicketPerDraft() throws Exception {
        when(responder.write(any(), any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any()))
                .thenReturn("ok");
        when(verifier.verify(any(), any(), any())).thenReturn(new Verifier.Decision("SURE", ""));
        when(ticketWriter.draft(any())).thenReturn(new TicketDraft("Portátil que no enciende", "No enciende."));
        when(classifier.classify(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RouterDecision("SUPPORT", 123L, "NONE", "NONE", true));
        Long draftId = conversation.chat(USER, "c-parallel",
                "El portátil que me llegó ayer no enciende y trae la carcasa rota por una esquina").confirm().draftId();
        int before = tickets.findByUserIdOrderByCreatedAtDesc(USER).size();

        inParallel(() -> conversation.chat(USER, "c-parallel", null, UiAction.CONFIRM_TICKET, draftId));

        assertThat(tickets.findByUserIdOrderByCreatedAtDesc(USER)).hasSize(before + 1);
    }

    @Test
    @DisplayName("The database alone also keeps one ticket per draft, and every caller gets that ticket")
    void theDatabaseKeepsOneTicketPerDraft() throws Exception {
        var created = inParallel(() -> ticketService.createTicket("draft-parallel", USER, 123L, "Asunto", "Detalle"));

        assertThat(created).extracting(TicketCreated::ticketId).hasSize(CLICKS).containsOnly(created.get(0).ticketId());
    }

    @Test
    @DisplayName("Cancelling the same order at once from several conversations succeeds once and refuses the rest")
    void oneCancellationPerOrder() throws Exception {
        var results = inParallel(() -> orderService.cancelOrder(456L, USER));

        assertThat(results).filteredOn(r -> r.cancelled()).hasSize(1);
        assertThat(orders.findById(456L).orElseThrow().getStatus()).isEqualTo(OrderStatus.CANCELLED);
    }

    private static <R> List<R> inParallel(Callable<R> call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(CLICKS);
        try {
            CyclicBarrier start = new CyclicBarrier(CLICKS);
            List<Future<R>> running = new ArrayList<>();
            for (int i = 0; i < CLICKS; i++) {
                running.add(pool.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            List<R> results = new ArrayList<>();
            for (Future<R> future : running) {
                results.add(future.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
