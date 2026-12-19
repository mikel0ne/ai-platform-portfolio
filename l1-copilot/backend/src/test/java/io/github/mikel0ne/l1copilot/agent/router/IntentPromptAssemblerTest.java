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
        assertThat(assembler.isFragmented(shape)).isTrue();
        assertThat(assembler.template(shape)).isEqualTo(read("/router-prompts/" + fixture + ".txt"));
    }

    @Test
    @DisplayName("Every other state shape, with no measured variant, gets the complete prompt")
    void unmeasuredShapesGetTheCompletePrompt() throws IOException {
        String full = read(IntentPromptAssembler.FULL_PROMPT);
        List<String> measured = measuredShapes().map(a -> a.get()[1].toString()).toList();
        int checked = 0;
        for (Awaiting awaiting : Awaiting.values()) {
            for (boolean candidates : new boolean[]{false, true}) {
                for (boolean focus : new boolean[]{false, true}) {
                    Shape shape = new Shape(awaiting, candidates, focus);
                    if (!measured.contains(shape.toString())) {
                        assertThat(assembler.isFragmented(shape)).as(shape.toString()).isFalse();
                        assertThat(assembler.template(shape)).as(shape.toString()).isEqualTo(full);
                        checked++;
                    }
                }
            }
        }
        assertThat(checked).isEqualTo(13);
    }

    @Test
    @DisplayName("Each pending state mounts only the blocks that apply to it")
    void blocksFollowTheAwaitingState() {
        assertThat(assembler.blocks(new Shape(Awaiting.NOTHING, false, false)))
                .contains("rule_nothing", "security_c_nothing", "rule_intent_change")
                .doesNotContain("rule_order_choice", "rule_confirm", "rule_ticket_info", "rule_digression",
                        "rule_sticky_focus", "context_candidates", "context_focus", "example_order_choice");
        assertThat(assembler.blocks(new Shape(Awaiting.NOTHING, false, true)))
                .contains("rule_nothing", "context_focus", "rule_sticky_focus", "rule_intent_change_sticky")
                .doesNotContain("rule_digression", "rule_confirm");
        assertThat(assembler.blocks(new Shape(Awaiting.ORDER_CHOICE, true, false)))
                .contains("context_candidates", "rule_order_choice", "example_order_choice", "rule_digression",
                        "security_c_other")
                .doesNotContain("rule_nothing", "rule_confirm", "rule_sticky_focus", "rule_ticket_info");
        assertThat(assembler.blocks(new Shape(Awaiting.CANCEL_CONFIRM, false, true)))
                .contains("rule_confirm", "security_c_confirm", "context_focus", "rule_digression")
                .doesNotContain("rule_nothing", "rule_order_choice", "rule_sticky_focus", "rule_ticket_info");
        assertThat(assembler.blocks(new Shape(Awaiting.TICKET_INFO, false, false)))
                .contains("rule_ticket_info", "rule_digression")
                .doesNotContain("rule_nothing", "rule_confirm", "rule_order_choice", "context_focus");
    }

    @Test
    @DisplayName("Fragmented prompts are shorter than the complete one, NOTHING by about 16 %")
    void nothingPromptIsAboutSixteenPercentShorter() throws IOException {
        String full = read(IntentPromptAssembler.FULL_PROMPT);
        String nothing = assembler.template(new Shape(Awaiting.NOTHING, false, false));

        assertThat(nothing.length()).isLessThan(full.length());
        assertThat((double) nothing.length() / full.length()).isBetween(0.80, 0.88);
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
