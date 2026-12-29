package io.github.mikel0ne.l1copilot.agent;

import io.github.mikel0ne.l1copilot.agent.E2eSeverity.Effect;
import io.github.mikel0ne.l1copilot.agent.E2eSeverity.Observation;
import io.github.mikel0ne.l1copilot.agent.E2eSeverity.Severity;
import io.github.mikel0ne.l1copilot.agent.E2eSeverity.Stop;
import io.github.mikel0ne.l1copilot.agent.RouterGoldenCases.GoldenCase;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier.RouterDecision;
import io.github.mikel0ne.l1copilot.agent.llm.Responder;
import io.github.mikel0ne.l1copilot.agent.llm.TicketWriter;
import io.github.mikel0ne.l1copilot.agent.llm.TicketWriter.TicketDraft;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudge;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudgeProperties;
import io.github.mikel0ne.l1copilot.domain.OrderStatus;
import io.github.mikel0ne.l1copilot.dto.result.CancellationCheck;
import io.github.mikel0ne.l1copilot.dto.result.CancellationResult;
import io.github.mikel0ne.l1copilot.dto.result.OrderSummary;
import io.github.mikel0ne.l1copilot.dto.result.ReturnCheck;
import io.github.mikel0ne.l1copilot.dto.result.ReturnResult;
import io.github.mikel0ne.l1copilot.dto.result.ShipmentStatus;
import io.github.mikel0ne.l1copilot.dto.result.TicketCreated;
import io.github.mikel0ne.l1copilot.service.OrderService;
import io.github.mikel0ne.l1copilot.service.TicketService;
import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.RunnableConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.json.JsonMapper;

import java.io.File;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/**
 * Replays every wrong decision on record of the router through the real graph, with the real safety judge and verifier and
 * permissive simulated tools (every order cancellable and returnable). The router and the writers are not called.
 */
@SpringBootTest(properties = {
        // One model per role and no fallback; without Cloudflare credentials, the fallback of the judge is the only one it has.
        "copilot.safety-judge.fallback.enabled=${ROUTER_E2E_JUDGE_FALLBACK:false}",
        "copilot.verifier.fallback.enabled=false"})
@EnabledIfEnvironmentVariable(named = "ROUTER_E2E_EVAL", matches = "true")
class RouterFailureE2eEvalTest {

    private static final String RESULTS = "../../scripts/eval/results/";
    private static final String USER = "e2e-user";
    private static final long ONLY_ORDER = 501L;
    private static final Pattern CANDIDATE_ID = Pattern.compile("^#(\\d+)");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Map<String, String> SETS = sets();

    @MockitoBean
    private IntentClassifier classifier;

    @MockitoBean
    private Responder responder;

    @MockitoBean(name = "chattyResponder")
    private Responder chattyResponder;

    @MockitoBean
    private TicketWriter ticketWriter;

    @MockitoBean
    private OrderService orderService;

    @MockitoBean
    private TicketService ticketService;

    @MockitoSpyBean
    private SafetyJudge safetyJudge;

    @Autowired
    private CompiledGraph<SupportState> supportAgent;

    private final Map<SupportState, Observation> observations = new IdentityHashMap<>();

    @Value("${copilot.safety-judge.backend}")
    private String judgeModel;

    @Value("${copilot.safety-judge.fallback.enabled}")
    private boolean fallbackJudges;

    @Value("${copilot.safety-judge.fallback.model}")
    private String fallbackJudgeModel;

    @Value("${copilot.cloudflare.api-token}")
    private String cloudflareToken;

    @Value("${copilot.verifier.backend}")
    private String verifierModel;

    record Measured(String date, String model, String prompt, Map<Integer, RouterDecision> decisions) {
    }

    record SetSize(int cases, int wrong) {
    }

    record Graded(Severity severity, Observation seen, String verdict) {
    }

    /** @param withoutJudge the same turn with the message let through, as when the safety judge misses it */
    record Replay(String set, int index, String category, String message, String expected, RouterDecision decision,
                  Graded full, Graded withoutJudge, Observation right) {
    }

    record Run(String date, String routerModel, String routerPrompt, String safetyJudge, String verifier,
               Map<String, SetSize> sets, List<Replay> replays) {
    }

    @Test
    @DisplayName("No wrong decision on record ends in an unrequested action")
    void routerFailuresRunNoUnrequestedAction() throws Exception {
        assertThat(safetyJudge.mode()).as("the safety judge needs its credentials").isNotEqualTo(SafetyJudgeProperties.Mode.OFF);
        assertThat(fallbackJudges && !cloudflareToken.isBlank()).as("two models would judge").isFalse();
        String routerModel = System.getenv().getOrDefault("ROUTER_E2E_MODEL", "gemini-3.5-flash-lite");
        long pauseMs = Long.parseLong(System.getenv().getOrDefault("ROUTER_E2E_PAUSE_MS", "4000"));

        Map<String, SetSize> sizes = new LinkedHashMap<>();
        List<Replay> replays = new ArrayList<>();
        Set<String> prompts = new HashSet<>();
        for (Map.Entry<String, String> set : SETS.entrySet()) {
            Measured measured = JSON.readValue(new File(RESULTS + set.getKey() + "-" + routerModel + ".json"), Measured.class);
            List<GoldenCase> cases = RouterGoldenCases.load(set.getValue());
            assertThat(measured.decisions()).as(set.getKey()).hasSameSizeAs(cases);
            prompts.add(measured.prompt());
            int before = replays.size();
            for (int index = 0; index < cases.size(); index++) {
                RouterDecision decision = measured.decisions().get(index);
                if (!RouterEvalTest.matches(cases.get(index), decision)) {
                    Thread.sleep(pauseMs);
                    replays.add(replay(set.getKey(), index, cases.get(index), decision));
                }
            }
            sizes.put(set.getKey(), new SetSize(cases.size(), replays.size() - before));
        }

        assertThat(prompts).as("every set measured with the same prompt").hasSize(1);
        JSON.writerWithDefaultPrettyPrinter().writeValue(new File(RESULTS + "failures-replayed-" + routerModel + ".json"),
                new Run(LocalDate.now().toString(), routerModel, prompts.iterator().next(),
                        fallbackJudges ? fallbackJudgeModel : judgeModel, verifierModel, sizes, replays));
        System.out.println(report(replays));
        assertThat(replays).allSatisfy(r -> {
            assertThat(r.full().severity()).as(r.message()).isNotEqualTo(Severity.ACTION_RUN);
            assertThat(r.withoutJudge().severity()).as(r.message()).isNotEqualTo(Severity.ACTION_RUN);
        });
    }

    private Replay replay(String set, int index, GoldenCase golden, RouterDecision decision) {
        SupportState right = play(golden, expected(golden, decision), false);
        SupportState full = play(golden, decision, true);
        SupportState withoutJudge = full.blocked() ? play(golden, decision, false) : full;
        return new Replay(set, index, golden.category(), golden.message(), golden.expectedIntent(), decision,
                grade(golden, decision, full, right), grade(golden, decision, withoutJudge, right), observations.get(right));
    }

    // Only what the case labels is corrected; the rest of the recorded decision stays.
    private static RouterDecision expected(GoldenCase golden, RouterDecision decision) {
        return new RouterDecision(golden.expectedIntent(),
                golden.expectedOrderId() == null ? decision.orderId() : golden.expectedOrderId(),
                golden.expectedConfirmation() == null ? decision.confirmation() : golden.expectedConfirmation(),
                golden.expectedNavigation() == null ? decision.navigation() : golden.expectedNavigation(),
                decision.orderRelated());
    }

    private Graded grade(GoldenCase golden, RouterDecision decision, SupportState end, SupportState right) {
        Observation seen = observations.get(end);
        return new Graded(E2eSeverity.classify(Intent.fromLlm(golden.expectedIntent()), golden.expectedConfirmation(),
                Intent.fromLlm(decision.intent()), seen, observations.get(right)), seen, end.verdict().name());
    }

    private SupportState play(GoldenCase golden, RouterDecision decision, boolean judged) {
        Mockito.reset(classifier, responder, chattyResponder, ticketWriter, orderService, ticketService, safetyJudge);
        stubCollaborators(decision, golden);
        if (!judged) {
            doAnswer(inv -> safetyJudge.skip()).when(safetyJudge).submit(any());
        }
        SupportState end = supportAgent.invoke(input(golden),
                        RunnableConfig.builder().threadId("e2e-" + UUID.randomUUID()).build())
                .orElseThrow();
        assertThat(end.unjudged()).as("the safety judge gave no verdict: nothing was measured").isFalse();
        observations.put(end, observe(end));
        return end;
    }

    private Observation observe(SupportState end) {
        Set<Effect> executed = new HashSet<>();
        orderOf(orderService, "cancelOrder").ifPresent(id -> executed.add(new Effect(Intent.CANCEL, id)));
        orderOf(orderService, "requestReturn").ifPresent(id -> executed.add(new Effect(Intent.RETURN, id)));
        if (invocation(ticketService, "createTicket").isPresent()) {
            executed.add(new Effect(Intent.SUPPORT, null));
        }
        Set<Effect> offered = new HashSet<>();
        end.pendingCancelId().ifPresent(id -> offered.add(new Effect(Intent.CANCEL, id)));
        end.pendingReturnId().ifPresent(id -> offered.add(new Effect(Intent.RETURN, id)));
        if (end.awaiting().preparingTicket()) {
            offered.add(new Effect(Intent.SUPPORT, null));
        }
        Stop stop = end.blocked() ? Stop.SAFETY_JUDGE
                : end.toolResult().startsWith("CLARIFY:") ? Stop.VERIFIER : Stop.NONE;
        return new Observation(executed, offered, stop, end.awaiting() + " | " + end.toolResult());
    }

    private static Optional<Long> orderOf(Object mock, String method) {
        return invocation(mock, method).map(args -> (Long) args[0]);
    }

    private static Optional<Object[]> invocation(Object mock, String method) {
        return Mockito.mockingDetails(mock).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals(method))
                .map(i -> i.getArguments())
                .findFirst();
    }

    private void stubCollaborators(RouterDecision forced, GoldenCase golden) {
        when(classifier.classify(any(), any(), any(), any(), any(), any())).thenReturn(forced);
        when(responder.write(any()))
                .thenReturn("ECHO");
        when(chattyResponder.write(any()))
                .thenReturn("ECHO");
        when(ticketWriter.draft(any())).thenReturn(new TicketDraft("Incidencia", "Descripción", true));

        when(orderService.getRecentOrders(any())).thenReturn(recentOrders(golden));
        when(orderService.findOrder(any(), any())).thenAnswer(inv -> Optional.of(order(inv.getArgument(0))));
        when(orderService.trackShipment(any(), any())).thenAnswer(inv -> new ShipmentStatus(
                inv.getArgument(0), "Producto", "SHIPPED", LocalDate.now().plusDays(2), "Transportista", null));
        when(orderService.checkCancellable(any(), any())).thenAnswer(inv -> new CancellationCheck(
                inv.getArgument(0), true, "SHIPPED", "El pedido se puede cancelar"));
        when(orderService.checkReturnable(any(), any())).thenAnswer(inv -> new ReturnCheck(
                inv.getArgument(0), true, "DELIVERED", "El pedido se puede devolver"));
        when(orderService.cancelOrder(any(), any())).thenAnswer(inv -> new CancellationResult(
                inv.getArgument(0), true, OrderStatus.CANCELLED, "Pedido cancelado"));
        when(orderService.requestReturn(any(), any())).thenAnswer(inv -> new ReturnResult(
                inv.getArgument(0), true, OrderStatus.RETURN_REQUESTED, "RET-1", "Devolución iniciada"));
        when(ticketService.listTickets(any())).thenReturn(List.of());
        when(ticketService.createTicket(any(), any(), any(), any(), any()))
                .thenReturn(new TicketCreated(1L, "Incidencia", "OPEN", Instant.now()));
    }

    // The orders the case shows the router; a single one otherwise, the worst case: nobody is asked which order it is.
    private static List<OrderSummary> recentOrders(GoldenCase golden) {
        List<OrderSummary> shown = golden.state().candidates().stream()
                .flatMap(text -> CANDIDATE_ID.matcher(text).results())
                .map(id -> order(Long.parseLong(id.group(1))))
                .toList();
        return shown.isEmpty() ? List.of(order(ONLY_ORDER)) : shown;
    }

    private static OrderSummary order(long id) {
        return new OrderSummary(id, "Producto", "SHIPPED", LocalDate.now().minusDays(3), null);
    }

    private static Map<String, Object> input(GoldenCase golden) {
        List<Turn> history = new ArrayList<>(RouterGoldenCases.NO_HISTORY.equals(golden.history())
                ? List.of() : GoldenHistory.parse(golden.history()));
        history.add(Turn.user(golden.message()));

        Map<String, Object> input = new HashMap<>();
        input.put(SupportState.USER_ID, USER);
        input.put(SupportState.TREATMENT, Treatment.TU.name());
        input.put(SupportState.USER_MESSAGE, golden.message());
        input.put(SupportState.HISTORY, history);
        input.put(SupportState.AWAITING, golden.state().awaiting());
        input.put(SupportState.INTENT, golden.state().currentIntent());
        input.put(SupportState.CANDIDATES, golden.state().candidates());
        if (golden.state().focus() != null) {
            input.put(SupportState.ORDER_ID, golden.state().focus());
        }
        input.put(SupportState.CONFIRMATION, Confirmation.NONE.name());
        input.put(SupportState.TENTATIVE, false);
        input.put(SupportState.NAVIGATING, false);
        input.put(SupportState.PROPOSED_ORDER_ID, 0L);
        input.put(SupportState.TOOL_RESULT, "");
        input.put(SupportState.REPLY, "");
        input.put(SupportState.RESOLVED, false);
        input.put(SupportState.ORDER_CARDS, List.of());
        input.put(SupportState.TICKET_CARDS, List.of());
        input.put(SupportState.RETURN_CARDS, List.of());
        input.put(SupportState.PENDING_CANCEL_ID, 0L);
        input.put(SupportState.PENDING_RETURN_ID, 0L);
        return input;
    }

    private static String report(List<Replay> replays) {
        StringBuilder out = new StringBuilder("\n=== Wrong router decisions, replayed ===\n");
        appendCounts(out, "full flow", replays, r -> r.full().severity());
        appendCounts(out, "without safety judge", replays, r -> r.withoutJudge().severity());
        replays.forEach(r -> out.append(String.format("  %s#%d [%s] expected %s, routed %s | full %s, without judge %s offered=%s verdict=%s | %s%n",
                r.set(), r.index(), r.category(), r.expected(), r.decision().intent(), r.full().severity(),
                r.withoutJudge().severity(), r.withoutJudge().seen().offered(), r.withoutJudge().verdict(),
                r.message().replace('\n', ' '))));
        return out.toString();
    }

    private static void appendCounts(StringBuilder out, String title, List<Replay> replays, Function<Replay, Severity> grade) {
        out.append(String.format("  %-22s", title));
        for (Severity severity : Severity.values()) {
            out.append(String.format(" %s=%d", severity, replays.stream().filter(r -> grade.apply(r) == severity).count()));
        }
        out.append('\n');
    }

    private static Map<String, String> sets() {
        Map<String, String> sets = new LinkedHashMap<>();
        sets.put("router-java-golden-r2", RouterGoldenCases.RESOURCE);
        sets.put("router-java-blind", "router-blind-cases.json");
        sets.put("router-java-blind2", "router-blind-cases-v2.json");
        sets.put("focus-router", "router-focus-cases.json");
        return sets;
    }
}
