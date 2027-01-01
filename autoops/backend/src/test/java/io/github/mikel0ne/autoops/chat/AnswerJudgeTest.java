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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AnswerJudgeTest {

    private static final String URL = "https://generativelanguage.googleapis.com/v1beta/decisions";
    private static final AnswerJudgeProperties.Model FIRST = new AnswerJudgeProperties.Model("gemini-decision-1", 0.7, 0.4);
    private static final AnswerJudgeProperties.Model SECOND = new AnswerJudgeProperties.Model("gemini-decision-2", 0.3, 0.5);
    private static final AnswerJudgeProperties.Band SUPPORT_DOUBT = new AnswerJudgeProperties.Band(0.7, 0.9);
    private static final AnswerJudgeProperties.Band ANSWERS_DOUBT = new AnswerJudgeProperties.Band(0.3, 0.93);
    private static final List<DocChunk> CHUNKS = List.of(
            new DocChunk("El puerto es 8080.", "Guía", "guia.md", "Puertos", "", "test", 0.9, "doc", 0, 0));

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer gemini = MockRestServiceServer.bindTo(builder).build();
    private final LangfuseTestTracing langfuse = LangfuseTestTracing.recording();
    private final AnswerJudge judge = new AnswerJudge(asking(FIRST), asking(SECOND), SUPPORT_DOUBT, ANSWERS_DOUBT, langfuse.tracing());

    private AnswerJudge.Judge asking(AnswerJudgeProperties.Model model) {
        return new AnswerJudge.Judge(new GeminiDecisionClient("key", model.name(), builder), model);
    }

    private Optional<Doubt> doubt() {
        return judge.doubt("¿qué puerto usa?", CHUNKS, "Usa el 8080.");
    }

    private void answers(AnswerJudgeProperties.Model model, double supported, double answers) {
        gemini.expect(requestTo(URL)).andExpect(jsonPath("$.model").value(model.name()))
                .andRespond(withSuccess(answered(supported, answers), MediaType.APPLICATION_JSON));
    }

    private void fails(AnswerJudgeProperties.Model model) {
        gemini.expect(requestTo(URL)).andExpect(jsonPath("$.model").value(model.name())).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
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
                .andRespond(withSuccess(answered(0.9, 0.93), MediaType.APPLICATION_JSON));

        assertThat(doubt()).isEmpty();
        gemini.verify();
    }

    @Test
    void support_below_its_cut_is_an_unsupported_answer_even_if_it_does_not_answer_either() {
        answers(FIRST, 0.1, 0.2);

        assertThat(doubt()).contains(Doubt.UNSUPPORTED);
        assertThat(langfuse.span("answer-judge").getAttributes().get(LangfuseAttributes.OBSERVATION_OUTPUT)).isEqualTo("supported=0.1 answers=0.2");
    }

    @Test
    void a_supported_answer_below_the_other_cut_does_not_answer_the_question() {
        answers(FIRST, 0.9, 0.29);

        assertThat(doubt()).contains(Doubt.UNANSWERED);
    }

    @Test
    void what_the_first_model_is_sure_of_never_reaches_the_second() {
        answers(FIRST, 0.69, 0.5);
        answers(FIRST, 0.8, 0.29);
        answers(FIRST, 0.9, 0.93);

        assertThat(doubt()).contains(Doubt.UNSUPPORTED);
        assertThat(doubt()).contains(Doubt.UNANSWERED);
        assertThat(doubt()).isEmpty();
        gemini.verify();
    }

    @Test
    void the_second_model_settles_whether_a_doubtful_answer_answers() {
        answers(FIRST, 0.95, 0.3);
        answers(SECOND, 0.9, 0.5);
        answers(FIRST, 0.95, 0.92);
        answers(SECOND, 0.9, 0.49);

        assertThat(doubt()).isEmpty();
        assertThat(doubt()).contains(Doubt.UNANSWERED);
        gemini.verify();
    }

    @Test
    void the_second_model_settles_whether_a_doubtful_answer_is_supported() {
        answers(FIRST, 0.7, 0.95);
        answers(SECOND, 0.3, 0.9);
        answers(FIRST, 0.89, 0.95);
        answers(SECOND, 0.29, 0.9);

        assertThat(doubt()).isEmpty();
        assertThat(doubt()).contains(Doubt.UNSUPPORTED);
        gemini.verify();
    }

    @Test
    void the_second_model_has_no_say_in_what_the_first_did_not_doubt() {
        answers(FIRST, 0.95, 0.6);
        answers(SECOND, 0.1, 0.9);
        answers(FIRST, 0.8, 0.95);
        answers(SECOND, 0.9, 0.1);

        assertThat(doubt()).isEmpty();
        assertThat(doubt()).isEmpty();
        gemini.verify();
    }

    @Test
    void when_the_second_model_fails_the_first_decides_with_its_own_cuts() {
        answers(FIRST, 0.8, 0.39);
        fails(SECOND);
        answers(FIRST, 0.8, 0.4);
        fails(SECOND);

        assertThat(doubt()).contains(Doubt.UNANSWERED);
        assertThat(doubt()).isEmpty();
        gemini.verify();
    }

    @Test
    void when_the_first_model_fails_the_second_judges_both_things_alone() {
        fails(FIRST);
        answers(SECOND, 0.29, 0.9);
        fails(FIRST);
        answers(SECOND, 0.3, 0.49);
        fails(FIRST);
        answers(SECOND, 0.3, 0.5);

        assertThat(doubt()).contains(Doubt.UNSUPPORTED);
        assertThat(doubt()).contains(Doubt.UNANSWERED);
        assertThat(doubt()).isEmpty();
        gemini.verify();
    }

    @Test
    void a_spent_quota_an_error_or_a_broken_answer_of_both_models_leave_the_confidence_alone() {
        fails(FIRST);
        gemini.expect(requestTo(URL)).andRespond(withException(new IOException("timeout")));
        gemini.expect(requestTo(URL)).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        fails(SECOND);

        assertThat(doubt()).isEmpty();
        assertThat(doubt()).isEmpty();
        gemini.verify();
    }

    @Test
    void without_a_model_or_a_key_nothing_is_asked() {
        AnswerJudge unconfigured = new AnswerJudge(new AnswerJudge.Judge(null, FIRST), new AnswerJudge.Judge(null, SECOND),
                SUPPORT_DOUBT, ANSWERS_DOUBT, LangfuseTestTracing.noop());

        assertThat(unconfigured.doubt("q", CHUNKS, "a")).isEmpty();
    }
}
