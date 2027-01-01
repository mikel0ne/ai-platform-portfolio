package io.github.mikel0ne.autoops.chat;

import io.github.mikel0ne.autoops.rag.DocChunk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CitationsTest {

    private static final List<DocChunk> CHUNKS = List.of(chunk("l1/03-infra.md", "https://git/l1/03-infra.md#bd"), chunk("autoops/03-weaviate.md", ""),
            chunk("l1/03-infra.md", "https://git/l1/03-infra.md#bd"));

    private static DocChunk chunk(String source, String url) {
        return new DocChunk("text", "Title", source, "Section", url, "git", 0, "doc", 0, 0);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "El puerto es 15432 [2].                | El puerto es 15432¹.",
            "El puerto es 15432[2].                 | El puerto es 15432¹.",
            "Es 15432 [1][3].                       | Es 15432[¹](https://git/l1/03-infra.md#bd).",
            "Es 15432 [2, 1] y nada más             | Es 15432¹ [²](https://git/l1/03-infra.md#bd) y nada más",
            "Un fragmento que no existe [9].        | Un fragmento que no existe.",
            "Usa `args[1]` [2]                      | Usa `args[1]`¹",
            "¡Atención![1]                          | ¡Atención! [¹](https://git/l1/03-infra.md#bd)",
            "Sin citas                              | Sin citas"})
    void numbers_become_footnotes(String written, String shown) {
        assertThat(Citations.resolve(written, CHUNKS).text()).isEqualTo(shown);
    }

    @Test
    void sources_are_numbered_by_first_appearance_and_listed_in_that_order() {
        Citations.Resolved resolved = Citations.resolve("Uno [2]. Dos [1]. Otra vez [2][3].", CHUNKS);

        assertThat(resolved.text()).isEqualTo("Uno¹. Dos[²](https://git/l1/03-infra.md#bd). "
                + "Otra vez¹ [²](https://git/l1/03-infra.md#bd).");
        assertThat(resolved.sources()).containsExactly(CHUNKS.get(1), CHUNKS.get(0));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "[0] La documentación interna no cubre esto.      | La documentación interna no cubre esto.",
            "[0] No está el de AutoOps; el de L1 es X [2].     | No está el de AutoOps; el de L1 es X."})
    void a_declined_answer_loses_the_mark_and_cites_nothing(String written, String shown) {
        Citations.Resolved resolved = Citations.resolve(written, CHUNKS);

        assertThat(resolved.declined()).isTrue();
        assertThat(resolved.sources()).isEmpty();
        assertThat(resolved.text()).isEqualTo(shown);
    }

    @Test
    void a_zero_further_on_does_not_decline_the_answer() {
        assertThat(Citations.resolve("El primero es args[0] [2].", CHUNKS).declined()).isFalse();
    }

    @Test
    void a_code_block_is_left_alone() {
        String answer = "Ejecuta [2]:\n\n```bash\necho ${a[1]}\n```\n\nListo [2]";

        assertThat(Citations.resolve(answer, CHUNKS).text())
                .isEqualTo("Ejecuta¹:\n\n```bash\necho ${a[1]}\n```\n\nListo¹");
    }

    @Test
    void the_judge_reads_the_answer_without_the_numbers_it_cites() {
        assertThat(Citations.withoutNumbers("El puerto es 8080 [1][2], como `args[0]` [3].")).isEqualTo("El puerto es 8080, como `args[0]`.");
    }
}
