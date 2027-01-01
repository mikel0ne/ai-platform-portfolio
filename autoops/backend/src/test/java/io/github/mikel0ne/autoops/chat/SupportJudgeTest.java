package io.github.mikel0ne.autoops.chat;

import io.github.mikel0ne.autoops.llm.decision.GeminiDecisionClient;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTestTracing;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseAttributes;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class SupportJudgeTest {

    private static final String URL = "https://generativelanguage.googleapis.com/v1beta/decisions";
    private static final SupportJudgeProperties PROPERTIES = new SupportJudgeProperties("gemini-decision-1", Duration.ofSeconds(3), 0.7);
    private static final List<DocChunk> CHUNKS = List.of(
            new DocChunk("El puerto es 8080.", "Guía", "guia.md", "Puertos", "", "test", 0.9, "doc", 0, 0));

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer gemini = MockRestServiceServer.bindTo(builder).build();
    private final LangfuseTestTracing langfuse = LangfuseTestTracing.recording();
    private final SupportJudge judge = new SupportJudge(new GeminiDecisionClient("key", "gemini-decision-1", builder), PROPERTIES, langfuse.tracing());

    private boolean unsupported() {
        return judge.unsupported("¿qué puerto usa?", CHUNKS, "Usa el 8080.");
    }

    private static String answered(double supported) {
        return "{\"answers\":{\"support\":{\"choice\":\"X\",\"probabilities\":{\"SUPPORTED\":%s,\"UNSUPPORTED\":%s}}}}".formatted(supported, 1 - supported);
    }

    @Test
    void it_sends_the_measured_request_with_the_passages_the_writer_read() {
        gemini.expect(requestTo(URL))
                .andExpect(jsonPath("$.model").value("gemini-decision-1"))
                .andExpect(jsonPath("$.input").value("PREGUNTA:\n¿qué puerto usa?\n\nFRAGMENTOS:\n[1] (guia.md · Puertos)\nEl puerto es 8080.\n\nRESPUESTA QUE SE EVALÚA:\nUsa el 8080.\n"))
                .andExpect(jsonPath("$.questions.support.type").value("choice"))
                .andExpect(jsonPath("$.questions.support.criteria.SUPPORTED").exists())
                .andExpect(jsonPath("$.questions.support.criteria.UNSUPPORTED").exists())
                .andRespond(withSuccess(answered(0.9), MediaType.APPLICATION_JSON));

        assertThat(unsupported()).isFalse();
        gemini.verify();
    }

    @Test
    void a_probability_below_the_cut_is_an_unsupported_answer() {
        gemini.expect(requestTo(URL)).andRespond(withSuccess(answered(0.1), MediaType.APPLICATION_JSON));

        assertThat(unsupported()).isTrue();
        assertThat(langfuse.span("support-judge").getAttributes().get(LangfuseAttributes.OBSERVATION_OUTPUT)).isEqualTo("0.1");
    }

    @Test
    void a_spent_quota_an_error_or_a_broken_answer_leave_the_confidence_alone() {
        gemini.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        gemini.expect(requestTo(URL)).andRespond(withException(new IOException("timeout")));
        gemini.expect(requestTo(URL)).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        assertThat(unsupported()).isFalse();
        assertThat(unsupported()).isFalse();
        assertThat(unsupported()).isFalse();
        gemini.verify();
    }

    @Test
    void without_a_model_or_a_key_nothing_is_asked() {
        assertThat(new SupportJudge(null, PROPERTIES, LangfuseTestTracing.noop()).unsupported("q", CHUNKS, "a")).isFalse();
    }
}
