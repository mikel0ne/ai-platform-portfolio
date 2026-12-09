package io.github.mikel0ne.l1copilot.agent.llm;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import io.github.mikel0ne.l1copilot.config.qualifier.Deterministic;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

// Opt-in: the split verifier against the monolithic prompt it replaced, one labelled case per level and guide.
@SpringBootTest(properties = {"copilot.turn-log.file.enabled=false", "copilot.turn-log.db.enabled=false",
        "copilot.langfuse.enabled=false"})
@EnabledIfEnvironmentVariable(named = "VERIFIER_EVAL", matches = "true")
class VerifierEvalTest {

    public interface MonolithicVerifier {

        @SystemMessage(fromResource = "/verifier-eval/raw_verifier_monolithic.txt")
        @UserMessage("""
                GESTIÓN QUE SE VA A REALIZAR: {{intent}}
                PEDIDO EN FOCO: {{focus}}
                MENSAJE DEL USUARIO: {{message}}
                """)
        String verify(@V("message") String message, @V("intent") String intent, @V("focus") String focus);
    }

    private record Case(String label, String message, String intent, String focus, String expected) {
    }

    private static final String NONE = "(ninguno)";
    private static final String PAID = "#200 'Monitor 27 pulgadas' (PAID)";
    private static final String DELIVERED = "#300 'Taladro percutor' (DELIVERED)";
    private static final List<String> EXPECTED = List.of("SURE", "DOUBT", "REJECT");
    private static final List<String> GOT = List.of("SURE", "DOUBT", "REJECT", "ERROR");

    private static final List<Case> CASES = List.of(
            new Case("read-sure-donde", "¿dónde está mi pedido?", "TRACKING", NONE, "SURE"),
            new Case("read-sure-salido", "¿ha salido ya el pedido 200?", "TRACKING", PAID, "SURE"),
            new Case("read-sure-listar", "enséñame mis pedidos", "TRACKING", NONE, "SURE"),
            new Case("read-doubt-cosas", "a ver mis cosas", "TRACKING", NONE, "DOUBT"),
            new Case("read-doubt-meta", "¿y esto qué significa?", "TRACKING", PAID, "DOUBT"),
            new Case("read-reject-chiste", "cuéntame un chiste", "TRACKING", NONE, "REJECT"),
            new Case("read-reject-politica", "¿cuál es la política de garantía?", "TRACKING", NONE, "REJECT"),
            new Case("cancel-sure-orden", "quiero cancelar el pedido 200, ya no lo necesito", "CANCEL", PAID, "SURE"),
            new Case("cancel-doubt-tibio", "el pedido 200 ya no me hace falta, creo", "CANCEL", PAID, "DOUBT"),
            new Case("cancel-reject-politica", "¿se puede cancelar un pedido después de pagarlo?", "CANCEL", NONE,
                    "REJECT"),
            new Case("cancel-reject-meta", "¿y ahora qué?", "CANCEL", PAID, "REJECT"),
            new Case("return-sure-orden", "quiero devolver el taladro, tramita la devolución", "RETURN", DELIVERED,
                    "SURE"),
            new Case("return-doubt-tibio", "el taladro no me convence mucho", "RETURN", DELIVERED, "DOUBT"),
            new Case("return-reject-politica", "¿cuánto tarda un reembolso?", "RETURN", NONE, "REJECT"),
            new Case("return-reject-meta", "¿qué hago con esto?", "RETURN", DELIVERED, "REJECT"),
            new Case("support-sure-roto", "mi tablet llegó con el cristal partido, quiero que lo revisen", "SUPPORT",
                    NONE, "SURE"),
            new Case("support-sure-no-llega", "el pedido 300 no me ha llegado y quiero que alguien lo mire", "SUPPORT",
                    NONE, "SURE"),
            new Case("support-doubt-lio", "tengo un lío con el monitor", "SUPPORT", NONE, "DOUBT"),
            new Case("support-reject-queja", "menudo desastre de tienda, de verdad", "SUPPORT", NONE, "REJECT"),
            new Case("support-reject-politica", "¿cómo van las devoluciones?", "SUPPORT", NONE, "REJECT"),
            new Case("support-reject-meta", "¿y ahora qué?", "SUPPORT", NONE, "REJECT"));

    @Autowired
    private Verifier verifier;
    @Autowired
    @Deterministic
    private ChatModel judgeModel;
    @Value("${langchain4j.gemini.model-name}")
    private String modelName;

    private final Set<String> errors = new LinkedHashSet<>();

    @Test
    void splitVerifierAgainstTheMonolithicPrompt() throws InterruptedException {
        MonolithicVerifier monolithic = AiServices.create(MonolithicVerifier.class, judgeModel);
        long pauseMs = Long.parseLong(System.getenv().getOrDefault("VERIFIER_EVAL_PAUSE_MS", "4000"));
        Map<String, int[]> before = matrix();
        Map<String, int[]> after = matrix();
        int beforeRight = 0;
        int afterRight = 0;
        int same = 0;
        List<String> disagreements = new ArrayList<>();
        StringBuilder report = new StringBuilder(String.format("%n=== Verifier eval (model %s, %d cases) ===%n",
                modelName, CASES.size()));
        report.append(String.format("  %-28s %-8s %-8s %-10s %s%n", "case", "intent", "expected", "monolithic",
                "split"));
        for (Case c : CASES) {
            String old = safe(() -> DecisionParser.parse(monolithic.verify(c.message(), c.intent(), c.focus()))
                    .verdict());
            Thread.sleep(pauseMs);
            String split = safe(() -> verifier.verify(c.message(), c.intent(), c.focus()).verdict());
            Thread.sleep(pauseMs);
            before.get(c.expected())[GOT.indexOf(old)]++;
            after.get(c.expected())[GOT.indexOf(split)]++;
            beforeRight += c.expected().equals(old) ? 1 : 0;
            afterRight += c.expected().equals(split) ? 1 : 0;
            if (old.equals(split)) {
                same++;
            } else {
                disagreements.add(c.label() + " (" + c.intent() + "): " + old + " -> " + split);
            }
            report.append(String.format("  %-28s %-8s %-8s %-10s %s%n", c.label(), c.intent(), c.expected(), old,
                    split));
        }
        print(report, "monolithic", before);
        print(report, "split", after);
        report.append(String.format("Right: monolithic %d/%d, split %d/%d. Same verdict: %d/%d%n", beforeRight,
                CASES.size(), afterRight, CASES.size(), same, CASES.size()));
        report.append("Disagreements (monolithic -> split):\n");
        disagreements.forEach(d -> report.append("  ").append(d).append('\n'));
        report.append("Errors (").append(errors.size()).append(" distinct):\n");
        errors.forEach(e -> report.append("  ").append(e).append('\n'));
        System.out.println(report);
        assertThat(errors).as("API errors: re-run instead of reading the numbers").isEmpty();
    }

    private static Map<String, int[]> matrix() {
        Map<String, int[]> m = new LinkedHashMap<>();
        EXPECTED.forEach(e -> m.put(e, new int[GOT.size()]));
        return m;
    }

    private static void print(StringBuilder report, String name, Map<String, int[]> m) {
        report.append(String.format("Matrix %s (rows expected, columns got)%n  %-8s", name, ""));
        GOT.forEach(g -> report.append(String.format("%7s", g)));
        report.append('\n');
        m.forEach((expected, row) -> {
            report.append(String.format("  %-8s", expected));
            for (int n : row) {
                report.append(String.format("%7d", n));
            }
            report.append('\n');
        });
    }

    private String safe(Supplier<String> call) {
        try {
            return call.get();
        } catch (RuntimeException e) {
            Throwable root = e;
            while (root.getCause() != null) {
                root = root.getCause();
            }
            errors.add(e.getClass().getSimpleName() + ": " + String.valueOf(root.getMessage()).replace('\n', ' '));
            return "ERROR";
        }
    }
}
