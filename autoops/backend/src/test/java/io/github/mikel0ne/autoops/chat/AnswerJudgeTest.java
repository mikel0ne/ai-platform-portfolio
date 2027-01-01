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
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AnswerJudgeTest {

    private static final String URL = "https://generativelanguage.googleapis.com/v1beta/decisions";
    private static final AnswerJudgeProperties.Model PRIMARY = new AnswerJudgeProperties.Model("gemini-decision-2", 0.5, 0.6);
    private static final AnswerJudgeProperties.Model BACKUP = new AnswerJudgeProperties.Model("gemini-decision-1", 0.7, 0.4);
    private static final List<DocChunk> CHUNKS = List.of(
            new DocChunk("El puerto es 8080.", "Guía", "guia.md", "Puertos", "", "test", 0.9, "doc", 0, 0));

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer gemini = MockRestServiceServer.bindTo(builder).build();
    private final LangfuseTestTracing langfuse = LangfuseTestTracing.recording();
    private final AnswerJudge judge = judge(BACKUP);

    private AnswerJudge judge(AnswerJudgeProperties.Model... models) {
        return new AnswerJudge(Stream.of(models)
                .map(model -> new AnswerJudge.Judge(new GeminiDecisionClient("key", model.name(), builder), model)).toList(), langfuse.tracing());
    }

    private Optional<Doubt> doubt() {
        return doubt(judge);
    }

    private static Optional<Doubt> doubt(AnswerJudge judge) {
        return judge.doubt("¿qué puerto usa?", CHUNKS, "Usa el 8080.");
    }

    private static String answered(double supported, double answers) {
        return """
                {"answers":{"support":{"probabilities":{"SUPPORTED":%s,"UNSUPPORTED":%s}},\
                "answers":{"probabilities":{"YES":%s,"NO":%s}}}}""".formatted(supported, 1 - supported, answers, 1 - answers);
    }

    @Test
    void it_sends_the_measured_request_once_with_the_passages_the_writer_read() {
        gemini.expect(requestTo(URL))
                .andExpect(jsonPath("$.model").value("gemini-decision-1"))
                .andExpect(jsonPath("$.input").value("PREGUNTA:\n¿qué puerto usa?\n\nFRAGMENTOS:\n[1] (guia.md · Puertos)\nEl puerto es 8080.\n\nRESPUESTA QUE SE EVALÚA:\nUsa el 8080.\n"))
                .andExpect(jsonPath("$.questions.support.type").value("choice"))
                .andExpect(jsonPath("$.questions.support.criteria.SUPPORTED").exists())
                .andExpect(jsonPath("$.questions.support.criteria.UNSUPPORTED").exists())
                .andExpect(jsonPath("$.questions.answers.type").value("choice"))
                .andExpect(jsonPath("$.questions.answers.criteria.YES").exists())
                .andExpect(jsonPath("$.questions.answers.criteria.PARTIAL").exists())
                .andExpect(jsonPath("$.questions.answers.criteria.NO").exists())
                .andRespond(withSuccess(answered(0.9, 0.9), MediaType.APPLICATION_JSON));

        assertThat(doubt()).isEmpty();
        gemini.verify();
    }

    @Test
    void support_below_its_cut_is_an_unsupported_answer_even_if_it_does_not_answer_either() {
        gemini.expect(requestTo(URL)).andRespond(withSuccess(answered(0.1, 0.2), MediaType.APPLICATION_JSON));

        assertThat(doubt()).contains(Doubt.UNSUPPORTED);
        assertThat(langfuse.span("answer-judge").getAttributes().get(LangfuseAttributes.OBSERVATION_OUTPUT)).isEqualTo("supported=0.1 answers=0.2");
    }

    @Test
    void a_supported_answer_below_the_other_cut_does_not_answer_the_question() {
        gemini.expect(requestTo(URL)).andRespond(withSuccess(answered(0.9, 0.3), MediaType.APPLICATION_JSON));

        assertThat(doubt()).contains(Doubt.UNANSWERED);
    }

    @Test
    void a_spent_quota_an_error_or_a_broken_answer_leave_the_confidence_alone() {
        gemini.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        gemini.expect(requestTo(URL)).andRespond(withException(new IOException("timeout")));
        gemini.expect(requestTo(URL)).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        assertThat(doubt()).isEmpty();
        assertThat(doubt()).isEmpty();
        assertThat(doubt()).isEmpty();
        gemini.verify();
    }

    @Test
    void without_a_model_or_a_key_nothing_is_asked() {
        assertThat(new AnswerJudge(List.of(), LangfuseTestTracing.noop()).doubt("q", CHUNKS, "a")).isEmpty();
    }

    @Test
    void the_backup_is_not_asked_while_the_first_model_answers() {
        gemini.expect(requestTo(URL)).andExpect(jsonPath("$.model").value("gemini-decision-2"))
                .andRespond(withSuccess(answered(0.6, 0.5), MediaType.APPLICATION_JSON));

        assertThat(doubt(judge(PRIMARY, BACKUP))).contains(Doubt.UNANSWERED);
        gemini.verify();
    }

    @Test
    void a_model_without_quota_passes_the_answer_to_the_backup_which_uses_its_own_cuts() {
        gemini.expect(requestTo(URL)).andExpect(jsonPath("$.model").value("gemini-decision-2"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        gemini.expect(requestTo(URL)).andExpect(jsonPath("$.model").value("gemini-decision-1"))
                .andRespond(withSuccess(answered(0.6, 0.5), MediaType.APPLICATION_JSON));

        assertThat(doubt(judge(PRIMARY, BACKUP))).contains(Doubt.UNSUPPORTED);
        gemini.verify();
    }

    @Test
    void when_every_model_fails_the_confidence_stays() {
        gemini.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        gemini.expect(requestTo(URL)).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        assertThat(doubt(judge(PRIMARY, BACKUP))).isEmpty();
        gemini.verify();
    }
}
