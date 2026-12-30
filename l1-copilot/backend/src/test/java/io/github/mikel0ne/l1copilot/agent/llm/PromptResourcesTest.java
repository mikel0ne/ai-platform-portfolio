package io.github.mikel0ne.l1copilot.agent.llm;

import dev.langchain4j.service.SystemMessage;
import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.router.IntentPromptAssembler;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

class PromptResourcesTest {

    private static final Map<Class<?>, List<String>> VARIABLES = Map.of(
            ResponderTemplate.class, List.of(),
            ReadRawVerifier.class, List.of(),
            ActionRawVerifier.class, List.of(),
            TicketWriter.class, List.of());

    @Test
    void every_system_prompt_resource_is_valid_utf8_with_its_variables() throws IOException {
        for (var entry : VARIABLES.entrySet()) {
            String path = fromResource(entry.getKey());
            String text;
            try (InputStream in = entry.getKey().getResourceAsStream(path)) {
                assertThat(in).as(path).isNotNull();
                text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }

            assertThat(text).as(path).isNotBlank().doesNotContain("\uFFFD", "\u00C3", "\u00C2");
            entry.getValue().forEach(variable -> assertThat(text).as(path).contains(variable));
        }
    }

    @Test
    void router_prompt_and_its_blocks_are_valid_utf8_with_their_variables() throws IOException {
        String full = new IntentPromptAssembler().completeTemplate();
        assertThat(full).isNotBlank().doesNotContain("\uFFFD", "\u00C3", "\u00C2")
                .contains("{{currentIntent}}", "{{awaiting}}", "{{candidates}}", "{{focusOrder}}");
        for (Awaiting awaiting : Awaiting.values()) {
            for (boolean candidates : new boolean[]{false, true}) {
                for (boolean focus : new boolean[]{false, true}) {
                    var shape = new IntentPromptAssembler.Shape(awaiting, candidates, focus);
                    String template = new IntentPromptAssembler().template(shape);
                    assertThat(template).as(shape.toString()).doesNotContain("\uFFFD", "\u00C3", "\u00C2", "<<")
                            .contains("{{currentIntent}}", "{{awaiting}}");
                }
            }
        }
    }

    @Test
    void asking_for_a_person_is_support_and_is_answered_without_promising_a_handover() throws IOException {
        assertThat(resource("/prompts/responder.txt"))
                .contains("no puedes pasarle directamente", "puedes abrir una incidencia");
        assertThat(new IntentPromptAssembler().completeTemplate())
                .contains("También es SUPPORT pedir que le atienda una persona");
    }

    @Test
    void split_verifier_prompts_keep_every_rule_of_the_monolithic_one() throws IOException {
        List<String> monolithic = lines("/verifier-eval/raw_verifier_monolithic.txt");
        List<String> read = lines("/prompts/read_verifier.txt");
        List<String> action = lines("/prompts/action_verifier.txt");

        assertThat(monolithic).filteredOn(l -> !l.startsWith("Umbral ") && REWORDED_FOR_ACTIONS.stream().noneMatch(l::startsWith))
                .allSatisfy(l -> assertThat(read.contains(l) || action.contains(l)).as(l).isTrue());
        assertThat(monolithic).containsAll(withoutContext(read));
        assertThat(List.of("- ACCIONES", "- Petición clara de cancelar", "- Petición clara de devolver"))
                .allSatisfy(rule -> assertThat(action).anyMatch(l -> l.startsWith(rule)));
        assertThat(read).contains(CONTEXT_HEADER);
        assertThat(action).contains(CONTEXT_HEADER);
        assertThat(read).noneMatch(l -> l.startsWith("- ACCIONES") || l.startsWith("Guías"));
        assertThat(action).noneMatch(l -> l.startsWith("- GESTIONES DE LECTURA"));
        assertThat(read).anyMatch(l -> l.contains("\"REJECT\""));
        assertThat(action).anyMatch(l -> l.contains("\"REJECT\""));
    }

    // The action prompt judges what is asked, not how it is worded, so these rules no longer match the monolithic text.
    private static final List<String> REWORDED_FOR_ACTIONS = List.of("- ACCIONES", "- Orden clara de ");

    private static final String CONTEXT_HEADER = "Contexto de la conversación:";

    private static List<String> withoutContext(List<String> prompt) {
        int start = prompt.indexOf(CONTEXT_HEADER);
        return start < 0 ? prompt : prompt.subList(0, start);
    }

    private static List<String> lines(String path) throws IOException {
        try (InputStream in = PromptResourcesTest.class.getResourceAsStream(path)) {
            assertThat(in).as(path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().filter(l -> !l.isBlank()).toList();
        }
    }

    private static String resource(String path) throws IOException {
        try (InputStream in = PromptResourcesTest.class.getResourceAsStream(path)) {
            assertThat(in).as(path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String fromResource(Class<?> type) {
        return Arrays.stream(type.getDeclaredMethods())
                .map(m -> m.getAnnotation(SystemMessage.class))
                .filter(Objects::nonNull)
                .findFirst().orElseThrow().fromResource();
    }
}
