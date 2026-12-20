package io.github.mikel0ne.l1copilot.agent.router;

import io.github.mikel0ne.l1copilot.agent.Awaiting;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Builds the router system prompt for the conversation state by concatenating the blocks under prompts/router, which are
 * its only source: every state shape drops the blocks its pending step cannot use. Only some shapes have a measured
 * prompt (see {@link #isMeasured}); the rest follow the same pruning rules, unmeasured. Outside an order choice the
 * candidates are the user's recent orders, with their own context and rule blocks (not part of the original prompt).
 */
public class IntentPromptAssembler {

    static final String BLOCKS = "/prompts/router/";
    public static final String NO_VALUE = "(ninguno)";

    public record Shape(Awaiting awaiting, boolean hasCandidates, boolean hasFocus) {

        boolean confirming() {
            return awaiting == Awaiting.CANCEL_CONFIRM || awaiting == Awaiting.RETURN_CONFIRM;
        }

        boolean stickyFocus() {
            return awaiting == Awaiting.NOTHING && hasFocus;
        }
    }

    private static final Set<Shape> MEASURED = Set.of(
            new Shape(Awaiting.NOTHING, false, false),
            new Shape(Awaiting.NOTHING, false, true),
            new Shape(Awaiting.ORDER_CHOICE, true, false),
            new Shape(Awaiting.CANCEL_CONFIRM, false, true),
            new Shape(Awaiting.RETURN_CONFIRM, false, true),
            new Shape(Awaiting.TICKET_INFO, false, false),
            new Shape(Awaiting.TICKET_INFO, false, true));

    private static final List<String> ALL_BLOCKS = List.of("intent_base", "context_candidates", "context_focus",
            "context_note_with_candidates", "rule_nothing", "security_head", "security_c_other", "security_tail",
            "rule_order_choice", "rule_explicit_order", "rule_sticky_focus", "rule_confirm", "rule_prudence",
            "rule_ticket_info", "rule_intent_change_sticky", "rule_digression", "rules_tail", "example_order_choice",
            "examples_tail");

    private static final Map<Awaiting, String> WAITING_FOR = Map.of(
            Awaiting.ORDER_CHOICE, "que elija un pedido",
            Awaiting.CANCEL_CONFIRM, "que confirme una cancelación",
            Awaiting.RETURN_CONFIRM, "que confirme una devolución",
            Awaiting.TICKET_INFO, "que describa una incidencia");

    private static final Pattern VARIABLE = Pattern.compile("\\{\\{(currentIntent|awaiting|candidates|focusOrder)}}");

    private final Map<String, String> resources = new ConcurrentHashMap<>();

    public static Shape shapeOf(String awaiting, String candidates, String focusOrder) {
        return new Shape(Awaiting.fromState(awaiting), isPresent(candidates), isPresent(focusOrder));
    }

    /** Whether the prompt of this shape was measured on the golden set (scripts/eval/prompt_fragment_eval.py). */
    public boolean isMeasured(Shape shape) {
        return MEASURED.contains(shape);
    }

    /** The prompt with the {{currentIntent}}, {{awaiting}}, {{candidates}} and {{focusOrder}} placeholders still in it. */
    public String template(Shape shape) {
        List<String> parts = new ArrayList<>();
        for (String block : blocks(shape)) {
            parts.add(expand(block, shape));
        }
        return String.join("\n", parts) + "\n";
    }

    /** Every block, none pruned and the per-state <<...>> markers unexpanded: the reference the pruned prompts derive from. */
    public String completeTemplate() {
        return ALL_BLOCKS.stream().map(block -> resource(BLOCKS + block + ".txt")).collect(Collectors.joining("\n")) + "\n";
    }

    public String assemble(String currentIntent, String awaiting, String candidates, String focusOrder) {
        Map<String, String> values = Map.of("currentIntent", currentIntent, "awaiting", awaiting,
                "candidates", candidates, "focusOrder", focusOrder);
        Matcher matcher = VARIABLE.matcher(template(shapeOf(awaiting, candidates, focusOrder)));
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(out, Matcher.quoteReplacement(values.get(matcher.group(1))));
        }
        return matcher.appendTail(out).toString();
    }

    /** Block resource names, in prompt order, of a fragmented shape. */
    public List<String> blocks(Shape shape) {
        boolean orderChoice = shape.awaiting() == Awaiting.ORDER_CHOICE;
        boolean nothing = shape.awaiting() == Awaiting.NOTHING;
        boolean showCandidates = orderChoice || shape.hasCandidates();
        List<String> blocks = new ArrayList<>();
        blocks.add("intent_base");
        if (orderChoice) {
            blocks.add("context_candidates");
        } else if (shape.hasCandidates()) {
            blocks.add("context_recent_orders");
        }
        if (shape.hasFocus()) {
            blocks.add("context_focus");
        }
        blocks.add(showCandidates ? "context_note_with_candidates" : "context_note");
        if (nothing) {
            blocks.add("rule_nothing");
        }
        blocks.add("security_head");
        blocks.add(shape.confirming() ? "security_c_confirm" : nothing ? "security_c_nothing" : "security_c_other");
        blocks.add("security_tail");
        if (orderChoice) {
            blocks.add("rule_order_choice");
        }
        blocks.add("rule_explicit_order");
        if (!orderChoice && shape.hasCandidates()) {
            blocks.add("rule_listed_orders");
        }
        if (shape.stickyFocus()) {
            blocks.add("rule_sticky_focus");
        }
        if (shape.confirming()) {
            blocks.add("rule_confirm");
        }
        blocks.add("rule_prudence");
        if (shape.awaiting() == Awaiting.TICKET_INFO) {
            blocks.add("rule_ticket_info");
        }
        blocks.add(shape.stickyFocus() ? "rule_intent_change_sticky" : "rule_intent_change");
        if (!nothing) {
            blocks.add("rule_digression");
        }
        blocks.add("rules_tail");
        if (orderChoice) {
            blocks.add("example_order_choice");
        }
        blocks.add("examples_tail");
        return blocks;
    }

    private String expand(String block, Shape shape) {
        String text = resource(BLOCKS + block + ".txt");
        Awaiting awaiting = shape.awaiting();
        return text.replace("<<state>>", awaiting.name())
                .replace("<<action>>", awaiting == Awaiting.RETURN_CONFIRM ? "RETURN" : "CANCEL")
                .replace("<<waiting>>", WAITING_FOR.getOrDefault(awaiting, ""));
    }

    private static boolean isPresent(String value) {
        return value != null && !value.isBlank() && !NO_VALUE.equals(value.strip());
    }

    private String resource(String path) {
        return resources.computeIfAbsent(path, IntentPromptAssembler::load);
    }

    private static String load(String path) {
        try (InputStream in = IntentPromptAssembler.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Router prompt resource not found: " + path);
            }
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
            return text.substring(0, text.length() - 1);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
