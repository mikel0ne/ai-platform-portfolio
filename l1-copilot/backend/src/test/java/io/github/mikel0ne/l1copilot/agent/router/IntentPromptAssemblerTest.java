package io.github.mikel0ne.l1copilot.agent.router;

import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.router.IntentPromptAssembler.Shape;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The expected texts are the v2 variants measured by scripts/eval/prompt_fragment_eval.py. Regenerate them with
 * {@code python -X utf8 scripts/eval/prompt_fragment_eval.py --export-fixtures l1-copilot/backend/src/test/resources/router-prompts}
 * whenever the script's variants change, and only then (the assembler must follow what was measured).
 */
class IntentPromptAssemblerTest {

    private final IntentPromptAssembler assembler = new IntentPromptAssembler();

    static Stream<Arguments> measuredShapes() {
        return Stream.of(
                Arguments.of("v2_nothing", new Shape(Awaiting.NOTHING, false, false)),
                Arguments.of("v2_nothing-focus", new Shape(Awaiting.NOTHING, false, true)),
                Arguments.of("v2_order-choice", new Shape(Awaiting.ORDER_CHOICE, true, false)),
                Arguments.of("v2_cancel-confirm", new Shape(Awaiting.CANCEL_CONFIRM, false, true)),
                Arguments.of("v2_return-confirm", new Shape(Awaiting.RETURN_CONFIRM, false, true)),
                Arguments.of("v2_ticket-info", new Shape(Awaiting.TICKET_INFO, false, false)),
                Arguments.of("v2_ticket-info-focus", new Shape(Awaiting.TICKET_INFO, false, true)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("measuredShapes")
    @DisplayName("Each measured state gets exactly the text of its measured v2 variant")
    void assembledTemplateIsTheMeasuredVariant(String fixture, Shape shape) throws IOException {
        assertThat(assembler.isMeasured(shape)).isTrue();
        assertThat(assembler.template(shape)).isEqualTo(read("/router-prompts/" + fixture + ".txt"));
    }

    @Test
    @DisplayName("Without a measured variant a state shape is still pruned by the same rules: 13 of the 20 shapes")
    void unmeasuredShapesFollowTheSameRules() {
        List<String> measured = measuredShapes().map(a -> a.get()[1].toString()).toList();
        int unmeasured = 0;
        for (Shape shape : allShapes()) {
            if (!measured.contains(shape.toString())) {
                assertThat(assembler.isMeasured(shape)).as(shape.toString()).isFalse();
                unmeasured++;
            }
            assertThat(assembler.template(shape).length()).as(shape.toString())
                    .isLessThan(assembler.completeTemplate().length());
        }
        assertThat(unmeasured).isEqualTo(13);
    }

    @Test
    @DisplayName("Every shape mounts the blocks of its pending step, its focus and its candidates, and no others")
    void everyShapeMountsOnlyItsBlocks() {
        for (Shape shape : allShapes()) {
            List<String> blocks = assembler.blocks(shape);
            Awaiting awaiting = shape.awaiting();
            boolean orderChoice = awaiting == Awaiting.ORDER_CHOICE;
            boolean confirming = awaiting == Awaiting.CANCEL_CONFIRM || awaiting == Awaiting.RETURN_CONFIRM;
            boolean nothing = awaiting == Awaiting.NOTHING;
            String name = shape.toString();

            assertThat(blocks).as(name).contains("intent_base", "security_head", "security_tail", "rule_explicit_order",
                    "rule_prudence", "rules_tail", "examples_tail");
            assertThat(blocks.contains("context_candidates")).as(name).isEqualTo(orderChoice);
            assertThat(blocks.contains("context_recent_orders")).as(name)
                    .isEqualTo(!orderChoice && shape.hasCandidates());
            assertThat(blocks.contains("rule_listed_orders")).as(name).isEqualTo(!orderChoice && shape.hasCandidates());
            assertThat(blocks.contains("context_focus")).as(name).isEqualTo(shape.hasFocus());
            assertThat(blocks.contains("rule_nothing")).as(name).isEqualTo(nothing);
            assertThat(blocks.contains("rule_order_choice")).as(name).isEqualTo(orderChoice);
            assertThat(blocks.contains("example_order_choice")).as(name).isEqualTo(orderChoice);
            assertThat(blocks.contains("rule_confirm")).as(name).isEqualTo(confirming);
            assertThat(blocks.contains("rule_ticket_info")).as(name).isEqualTo(awaiting == Awaiting.TICKET_INFO);
            assertThat(blocks.contains("rule_sticky_focus")).as(name).isEqualTo(nothing && shape.hasFocus());
            assertThat(blocks.contains("rule_digression")).as(name).isEqualTo(!nothing);
            assertThat(blocks.contains("rule_intent_change_sticky")).as(name).isEqualTo(nothing && shape.hasFocus());
            assertThat(blocks.contains("rule_intent_change")).as(name).isEqualTo(!(nothing && shape.hasFocus()));
            assertThat(blocks.contains("security_c_confirm")).as(name).isEqualTo(confirming);
            assertThat(blocks.contains("security_c_nothing")).as(name).isEqualTo(nothing);
            assertThat(blocks.contains("security_c_other")).as(name).isEqualTo(!confirming && !nothing);
        }
    }

    @Test
    @DisplayName("Recent orders outside an order choice get their own context and rule, and the measured shapes are untouched")
    void recentOrdersHaveTheirOwnBlocks() {
        String prompt = assembler.assemble("TRACKING", "NOTHING", "[\"#456 Ratón (PAID)\"]", "#123");

        assertThat(prompt).contains("Pedidos recientes del usuario")
                .contains("[\"#456 Ratón (PAID)\"]")
                .contains("2b. PEDIDOS RECIENTES")
                .contains("FOCO PEGAJOSO")
                .doesNotContain("Pedidos ya ofrecidos al usuario para elegir");
        assertThat(assembler.isMeasured(IntentPromptAssembler.shapeOf("NOTHING", "[\"#456 Ratón (PAID)\"]", "#123")))
                .isFalse();
        assertThat(assembler.assemble("TRACKING", "NOTHING", "(ninguno)", "#123"))
                .doesNotContain("Pedidos recientes del usuario").doesNotContain("2b. PEDIDOS RECIENTES");
    }

    @Test
    @DisplayName("All the blocks together are the original complete prompt, but for the lines that depend on the state")
    void completeTemplateIsTheOriginalPromptButForTheStateLines() throws IOException {
        List<String> original = read("/router-prompts/full_original.txt").lines().toList();
        List<String> complete = assembler.completeTemplate().lines().toList();
        List<String> edited = List.of("Ahora no hay nada pendiente", "Historial:", "C. ", "4. ", "5b. ");

        assertThat(complete.stream().filter(l -> edited.stream().noneMatch(l::startsWith)).toList())
                .isEqualTo(original.stream().filter(l -> edited.stream().noneMatch(l::startsWith)).toList());
        for (String prefix : edited.subList(1, edited.size())) {
            assertThat(complete.stream().filter(l -> l.startsWith(prefix)).count()).as(prefix).isEqualTo(1);
            assertThat(original.stream().filter(l -> l.startsWith(prefix)).count()).as(prefix).isEqualTo(1);
        }
        assertThat(original).noneMatch(l -> l.startsWith("Ahora no hay nada pendiente"));
        assertThat(complete).anyMatch(l -> l.startsWith("Ahora no hay nada pendiente"));
    }

    @Test
    @DisplayName("Pruned prompts are shorter than the original complete one, NOTHING by about 16 %")
    void nothingPromptIsAboutSixteenPercentShorter() throws IOException {
        String full = read("/router-prompts/full_original.txt");
        String nothing = assembler.template(new Shape(Awaiting.NOTHING, false, false));

        assertThat(nothing.length()).isLessThan(full.length());
        assertThat((double) nothing.length() / full.length()).isBetween(0.80, 0.88);
    }

    private static List<Shape> allShapes() {
        List<Shape> shapes = new ArrayList<>();
        List<Awaiting> seenByRouter = Stream.of(Awaiting.values()).map(Awaiting::asSeenByRouter).distinct().toList();
        for (Awaiting awaiting : seenByRouter) {
            for (boolean candidates : new boolean[]{false, true}) {
                for (boolean focus : new boolean[]{false, true}) {
                    shapes.add(new Shape(awaiting, candidates, focus));
                }
            }
        }
        return shapes;
    }

    @Test
    @DisplayName("State values are substituted in one pass, so a value that looks like a placeholder stays literal")
    void valuesAreSubstitutedInOnePass() {
        String prompt = assembler.assemble("TRACKING", "ORDER_CHOICE", "[\"#7 {{focusOrder}} monitor\"]", "(ninguno)");

        assertThat(prompt).contains("Intención vigente del turno anterior: TRACKING")
                .contains("El agente dejó pendiente: ORDER_CHOICE")
                .contains("Pedidos ya ofrecidos al usuario para elegir: [\"#7 {{focusOrder}} monitor\"]")
                .doesNotContain("{{currentIntent}}", "{{awaiting}}", "{{candidates}}");
        assertThat(prompt).doesNotContain("Pedido sobre el que ya se está trabajando");
    }

    @Test
    @DisplayName("Unknown or empty state falls back to NOTHING, as the router does")
    void unknownAwaitingIsNothing() {
        assertThat(assembler.assemble("NONE", "garbage", "(ninguno)", "(ninguno)"))
                .contains("Ahora no hay nada pendiente");
    }

    private static String read(String path) throws IOException {
        try (InputStream in = IntentPromptAssemblerTest.class.getResourceAsStream(path)) {
            assertThat(in).as(path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
    }
}
