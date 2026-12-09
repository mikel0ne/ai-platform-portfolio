package io.github.mikel0ne.l1copilot.agent.llm;

import dev.langchain4j.service.SystemMessage;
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
            IntentClassifier.class, List.of("{{currentIntent}}", "{{awaiting}}", "{{candidates}}", "{{focusOrder}}"),
            Responder.class, List.of(),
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
    void split_verifier_prompts_keep_every_rule_of_the_monolithic_one() throws IOException {
        List<String> monolithic = lines("/verifier-eval/raw_verifier_monolithic.txt");
        List<String> read = lines("/prompts/read_verifier.txt");
        List<String> action = lines("/prompts/action_verifier.txt");

        assertThat(monolithic).filteredOn(l -> !l.startsWith("Umbral "))
                .allSatisfy(l -> assertThat(read.contains(l) || action.contains(l)).as(l).isTrue());
        assertThat(monolithic).containsAll(read).containsAll(action);
        assertThat(read).noneMatch(l -> l.startsWith("- ACCIONES") || l.startsWith("Guías"));
        assertThat(action).noneMatch(l -> l.startsWith("- GESTIONES DE LECTURA"));
        assertThat(read).anyMatch(l -> l.contains("\"REJECT\""));
        assertThat(action).anyMatch(l -> l.contains("\"REJECT\""));
    }

    private static List<String> lines(String path) throws IOException {
        try (InputStream in = PromptResourcesTest.class.getResourceAsStream(path)) {
            assertThat(in).as(path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().filter(l -> !l.isBlank()).toList();
        }
    }

    private static String fromResource(Class<?> type) {
        return Arrays.stream(type.getDeclaredMethods())
                .map(m -> m.getAnnotation(SystemMessage.class))
                .filter(Objects::nonNull)
                .findFirst().orElseThrow().fromResource();
    }
}
