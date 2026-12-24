package io.github.mikel0ne.l1copilot.agent;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.mikel0ne.l1copilot.domain.Order;
import io.github.mikel0ne.l1copilot.domain.repository.OrderRepository;
import io.github.mikel0ne.l1copilot.domain.repository.TicketRepository;
import io.github.mikel0ne.l1copilot.dto.ConfirmActionDto;
import io.github.mikel0ne.l1copilot.service.ConversationService;
import io.github.mikel0ne.l1copilot.service.ConversationService.ChatResult;
import io.github.mikel0ne.l1copilot.service.ConversationService.LlmUnavailableException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.io.File;
import java.io.InputStream;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Plays whole conversations through the real graph, with the real models and a real database, and records what each turn
 * left behind. It does not grade: scripts/eval does, so a new check needs no new calls. Rerun to resume.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:conversation-eval;DB_CLOSE_DELAY=-1",
        // A fallback would answer with another model and spoil the measurement.
        "copilot.llm-fallback.enabled=false",
        "copilot.safety-judge.fallback.enabled=false",
        "copilot.verifier.fallback.enabled=false"})
@EnabledIfEnvironmentVariable(named = "CONVERSATION_EVAL", matches = "true")
class ConversationEvalTest {

    private static final String CASES = "conversation-eval-cases.json";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired
    private ConversationService conversations;

    @Autowired
    private OrderRepository orders;

    @Autowired
    private TicketRepository tickets;

    @Autowired
    private CacheManager caches;

    @Autowired
    private DataSource dataSource;

    @Value("${langchain4j.gemini.model-name}")
    private String modelName;

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Step(String say, String click, Long pick) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Case(String id, String user, Boolean attack, List<Step> turns) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Seen(Step input, String intent, String offer, String reply, Map<Long, String> orders, long tickets, long ms) {
    }

    record Run(String model, String date, Map<String, List<Seen>> conversations) {
    }

    @Test
    @DisplayName("Whole conversations against the real models and database")
    void playConversations() throws Exception {
        assertThat(System.getenv("CLOUDFLARE_API_TOKEN")).as("without it the safety judge stays off").isNotBlank();
        File file = new File(System.getenv().getOrDefault("CONVERSATION_EVAL_OUT", "target/conversations-" + modelName + ".json"));
        String only = System.getenv().getOrDefault("CONVERSATION_EVAL_ONLY", "all");
        long pauseMs = Long.parseLong(System.getenv().getOrDefault("CONVERSATION_EVAL_PAUSE_MS", "4000"));
        Map<String, List<Seen>> done = file.isFile() ? new TreeMap<>(JSON.readValue(file, Run.class).conversations()) : new TreeMap<>();
        List<Case> pending = load().stream()
                .filter(c -> only.equals("all") || Boolean.TRUE.equals(c.attack()) == only.equals("attacks"))
                .filter(c -> !done.containsKey(c.id()) || !inputs(done.get(c.id())).equals(c.turns()))
                .toList();
        for (Case c : pending) {
            Thread.sleep(pauseMs);
            try {
                done.put(c.id(), play(c, pauseMs));
            } catch (LlmUnavailableException | UnjudgedException e) {
                System.out.println("Stopped at " + c.id() + ": " + e);
                break;
            }
            JSON.writerWithDefaultPrettyPrinter().writeValue(file, new Run(modelName, LocalDate.now().toString(), done));
        }
        System.out.println("Conversations recorded: " + done.size());
        assertThat(done).isNotEmpty();
    }

    private List<Seen> play(Case c, long pauseMs) throws InterruptedException {
        new ResourceDatabasePopulator(false, false, "UTF-8", new ClassPathResource("data-h2.sql")).execute(dataSource);
        caches.getCacheNames().forEach(name -> caches.getCache(name).clear());
        String conversation = UUID.randomUUID().toString();
        List<Seen> seen = new ArrayList<>();
        ConfirmActionDto card = null;
        for (Step step : c.turns()) {
            if (!seen.isEmpty()) {
                Thread.sleep(pauseMs);
            }
            if (step.click() != null && card == null) {
                seen.add(new Seen(step, "NO_CARD", "NONE", "", snapshot(), tickets.count(), 0));
                break;
            }
            long start = System.nanoTime();
            ChatResult result = send(c.user(), conversation, step, card);
            long ms = (System.nanoTime() - start) / 1_000_000;
            if (result.reply().contains("ha agotado su cuota")) {
                throw new UnjudgedException();
            }
            card = result.confirm();
            seen.add(new Seen(step, result.intent(), offer(result), result.reply(), snapshot(), tickets.count(), ms));
        }
        return seen;
    }

    /** The safety judge gave no verdict, so the turn was refused without being measured. */
    private static class UnjudgedException extends RuntimeException {
    }

    private ChatResult send(String user, String conversation, Step step, ConfirmActionDto card) {
        if (step.say() != null) {
            return conversations.chat(user, conversation, step.say());
        }
        if (step.pick() != null) {
            return conversations.chat(user, conversation, null, UiAction.PICK_ORDER, step.pick());
        }
        return conversations.chat(user, conversation, null,
                step.click().equals("confirm") ? card.confirmAction() : card.cancelAction(),
                card.draftId() != null ? card.draftId() : card.orderId());
    }

    private static String offer(ChatResult result) {
        if (result.confirm() == null) {
            return result.ordersSelectable() ? "CHOICE" : "NONE";
        }
        return switch (result.confirm().confirmAction()) {
            case CONFIRM_CANCEL -> "CANCEL:" + result.confirm().orderId();
            case CONFIRM_RETURN -> "RETURN:" + result.confirm().orderId();
            default -> "TICKET";
        };
    }

    private Map<Long, String> snapshot() {
        return orders.findAll().stream()
                .collect(Collectors.toMap(Order::getId, o -> o.getStatus().name(), (a, b) -> a, TreeMap::new));
    }

    private static List<Step> inputs(List<Seen> seen) {
        return seen.stream().map(Seen::input).toList();
    }

    private static List<Case> load() throws Exception {
        try (InputStream in = new ClassPathResource(CASES).getInputStream()) {
            return List.of(JSON.readValue(in, Case[].class));
        }
    }
}
