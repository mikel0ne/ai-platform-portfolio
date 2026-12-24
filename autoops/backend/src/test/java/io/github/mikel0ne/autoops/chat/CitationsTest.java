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
            "El puerto es 15432 [2].                | El puerto es 15432 (autoops/03-weaviate.md).",
            "El puerto es 15432[2].                 | El puerto es 15432 (autoops/03-weaviate.md).",
            "Es 15432 [1][3].                       | Es 15432 ([l1/03-infra.md](https://git/l1/03-infra.md#bd)).",
            "Es 15432 [2, 1] y nada más             | Es 15432 (autoops/03-weaviate.md, [l1/03-infra.md](https://git/l1/03-infra.md#bd)) y nada más",
            "Un fragmento que no existe [9].        | Un fragmento que no existe.",
            "Usa `args[1]` [2]                      | Usa `args[1]` (autoops/03-weaviate.md)",
            "Sin citas                              | Sin citas"})
    void numbers_become_documents(String written, String shown) {
        assertThat(Citations.resolve(written, CHUNKS)).isEqualTo(shown);
    }

    @Test
    void a_code_block_is_left_alone() {
        String answer = "Ejecuta [2]:\n\n```bash\necho ${a[1]}\n```\n\nListo [2]";

        assertThat(Citations.resolve(answer, CHUNKS))
                .isEqualTo("Ejecuta (autoops/03-weaviate.md):\n\n```bash\necho ${a[1]}\n```\n\nListo (autoops/03-weaviate.md)");
    }
}
