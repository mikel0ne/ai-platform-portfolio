package io.github.mikel0ne.platform.commons.gemini;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WholeTextHttpClientBuilderTest {

    private static String response(String parts) {
        return "{\"candidates\":[{\"content\":{\"parts\":[" + parts + "],\"role\":\"model\"},\"finishReason\":\"STOP\"}]}";
    }

    @Test
    void joins_a_word_cut_between_parts() {
        String body = response("{\"text\":\"actualiza el secreto ejecut\"},{\"text\":\"ando el comando\"},{\"text\":\" siguiente\"}");

        assertThat(WholeTextHttpClientBuilder.withWholeTexts(body))
                .isEqualTo(response("{\"text\":\"actualiza el secreto ejecutando el comando siguiente\"}"));
    }

    @Test
    void keeps_the_signature_of_the_last_part() {
        String body = response("{\"text\":\"a\"},{\"text\":\"b\",\"thoughtSignature\":\"s\"}");

        assertThat(WholeTextHttpClientBuilder.withWholeTexts(body))
                .isEqualTo(response("{\"text\":\"ab\",\"thoughtSignature\":\"s\"}"));
    }

    @Test
    void does_not_mix_thoughts_or_function_calls_with_the_answer() {
        String thoughts = response("{\"text\":\"pienso\",\"thought\":true},{\"text\":\"respondo\"}");
        String call = response("{\"text\":\"busco\"},{\"functionCall\":{\"name\":\"search\"}},{\"text\":\"fin\"}");

        assertThat(WholeTextHttpClientBuilder.withWholeTexts(thoughts)).isEqualTo(thoughts);
        assertThat(WholeTextHttpClientBuilder.withWholeTexts(call)).isEqualTo(call);
    }

    @Test
    void leaves_any_other_body_as_it_came() {
        String embeddings = "{ \"embeddings\": [ {\"values\": [0.1]} ] }";

        assertThat(WholeTextHttpClientBuilder.withWholeTexts(embeddings)).isSameAs(embeddings);
        assertThat(WholeTextHttpClientBuilder.withWholeTexts("not json")).isEqualTo("not json");
        assertThat(WholeTextHttpClientBuilder.withWholeTexts(null)).isNull();
    }
}
