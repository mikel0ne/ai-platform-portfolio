package io.github.mikel0ne.autoops.rag;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class EmbeddingInputTest {

    private static final String MODEL = "gemini-embedding-2";

    @Test
    void the_title_of_a_document_is_its_heading_path_with_the_document_title_only_once() {
        assertThat(EmbeddingInput.document(MODEL, chunk("Guide", "Guide > Probes"), false)).isEqualTo("title: Guide > Probes | text: body");
        assertThat(EmbeddingInput.document(MODEL, chunk("Guide", "Probes"), false)).isEqualTo("title: Guide > Probes | text: body");
        assertThat(EmbeddingInput.document(MODEL, chunk(null, "Probes"), false)).isEqualTo("title: Probes | text: body");
    }

    @Test
    void a_document_without_title_says_none() {
        assertThat(EmbeddingInput.document(MODEL, chunk("", ""), false)).isEqualTo("title: none | text: body");
        assertThat(EmbeddingInput.document(MODEL, chunk(null, null), true)).isEqualTo("title: none | text: body");
    }

    @Test
    void any_other_model_gets_the_text_as_it_is() {
        assertThat(EmbeddingInput.query("gemini-embedding-001", "q")).isEqualTo("q");
        assertThat(EmbeddingInput.document("gemini-embedding-001", chunk("Guide", "Probes"), false)).isEqualTo("body");
        assertThat(EmbeddingInput.document("gemini-embedding-001", chunk("Guide", "Probes"), true)).isEqualTo("Guide > Probes\nbody");
    }

    private static Chunk chunk(String title, String section) {
        return new Chunk("body", "doc", title, "s.md", section, "", "local", 0, "h", 1);
    }
}
