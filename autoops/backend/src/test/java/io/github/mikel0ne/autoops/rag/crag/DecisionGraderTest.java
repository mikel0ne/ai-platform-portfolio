package io.github.mikel0ne.autoops.rag.crag;

import io.github.mikel0ne.autoops.llm.decision.GeminiDecisionClient;
import io.github.mikel0ne.autoops.llm.decision.TracedDecisionModel;
import io.github.mikel0ne.autoops.config.PromptLoader;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTestTracing;
import io.github.mikel0ne.autoops.rag.Confidence;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.RagResult;
import io.github.mikel0ne.autoops.rag.RagService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.github.mikel0ne.autoops.rag.crag.TestSupport.grades;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class DecisionGraderTest {

    private static final String URL = "https://generativelanguage.googleapis.com/v1beta/decisions";
    private static final CragProperties PROPS = new CragProperties(5, 2, 0.5, 3, 12, 10, 10, 25, 0.65);
    private static final GraderProperties GRADER = new GraderProperties("gemini-decision-1", Duration.ofSeconds(3), 0.5, 0.3, 0.7, 0.02);

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer gemini = MockRestServiceServer.bindTo(builder).build();
    private final LangfuseTestTracing langfuse = LangfuseTestTracing.recording();

    private RagResult search(TestSupport.ScoringRetriever retriever, List<String> chatGrades) {
        var chat = new TestSupport.ScriptedChatModel(chatGrades, List.of("r1", "r2"));
        var grader = new DecisionGrader(new TracedDecisionModel(new GeminiDecisionClient("key", "gemini-decision-1", builder), "gemini-decision-1",
                langfuse.tracing()), GRADER);
        var graph = new CragGraph(retriever, TestSupport.provider(chat), TestSupport.translator(chat), grader, PROPS, new PromptLoader(), LangfuseTestTracing.noop());
        return new RagService(TestSupport.whole(), graph, PROPS, LangfuseTestTracing.noop(), LangfuseTestTracing.noopScores()).search("q", 5);
    }

    private void answers(double... probabilities) {
        for (double answer : probabilities) {
            gemini.expect(requestTo(URL)).andRespond(withSuccess("""
                    {"answers":{"answer":{"probabilities":{"ANSWER":%s,"OTHER":%s}}}}""".formatted(answer, 1 - answer), MediaType.APPLICATION_JSON));
        }
    }

    private static List<String> texts(RagResult result) {
        return result.chunks().stream().map(DocChunk::text).toList();
    }

    @Test
    void it_sends_the_measured_request_and_reads_what_is_not_clearly_useless() {
        gemini.expect(requestTo(URL))
                .andExpect(jsonPath("$.input").value("PREGUNTA:\nq\n\nFRAGMENTOS:\n[1] [s.md · S]\ngood\n\n[2] [s.md · S]\nnear\n\n[3] [s.md · S]\nuseless\n"))
                .andExpect(jsonPath("$.questions.answer.criteria.ANSWER").exists())
                .andExpect(jsonPath("$.questions.answer.criteria.OTHER").exists())
                .andExpect(jsonPath("$.questions.answer.criteria.NOTHING").exists())
                .andRespond(withSuccess("{\"answers\":{\"answer\":{\"probabilities\":{\"ANSWER\":0.9}}}}", MediaType.APPLICATION_JSON));

        RagResult result = search(new TestSupport.ScoringRetriever(Map.of("good", .9, "near", .1, "useless", .01), List.of("good", "near", "useless")), List.of());

        assertThat(result.confidence()).isEqualTo(Confidence.HIGH);
        assertThat(result.iterations()).isZero();
        assertThat(texts(result)).containsExactly("good", "near");
        assertThat(langfuse.spanNames()).containsExactly("decision-grader");
    }

    @Test
    void a_good_score_settles_a_doubtful_answer_and_a_bad_one_searches_again() {
        answers(0.65);
        assertThat(search(new TestSupport.ScoringRetriever(Map.of("a", .95), List.of("a")), List.of()).iterations()).isZero();

        gemini.reset();
        answers(0.9, 0.9);
        RagResult retried = search(new TestSupport.ScoringRetriever(Map.of("a", .1, "b", .9), List.of("a"), List.of("b")), List.of());
        assertThat(retried.iterations()).isEqualTo(1);
        assertThat(texts(retried)).containsExactly("b", "a");
    }

    @Test
    void when_no_retry_is_left_an_answer_is_an_answer_whatever_its_score() {
        answers(0.6, 0.6, 0.6);

        RagResult result = search(new TestSupport.ScoringRetriever(Map.of("a", .01), List.of("a")), List.of());

        assertThat(result.iterations()).isEqualTo(2);
        assertThat(result.confidence()).isEqualTo(Confidence.HIGH);
        assertThat(texts(result)).containsExactly("a");
    }

    @Test
    void chunks_that_do_not_answer_are_read_with_caution_and_only_the_useless_ones_end_in_a_refusal() {
        answers(0.2, 0.2, 0.2);
        RagResult near = search(new TestSupport.ScoringRetriever(Map.of("near", .2), List.of("near")), List.of());
        assertThat(near.confidence()).isEqualTo(Confidence.LOW);
        assertThat(texts(near)).containsExactly("near");

        gemini.reset();
        answers(0.2, 0.2, 0.2);
        RagResult useless = search(new TestSupport.ScoringRetriever(Map.of("useless", .01), List.of("useless")), List.of());
        assertThat(useless.confidence()).isEqualTo(Confidence.NONE);
        assertThat(useless.chunks()).isEmpty();
        assertThat(useless.unjudged()).isFalse();
    }

    @Test
    void without_scores_the_answer_decides_alone_and_every_chunk_stays() {
        answers(0.8);

        RagResult result = search(new TestSupport.ScoringRetriever(Map.of(), List.of("a", "b")), List.of());

        assertThat(result.iterations()).isZero();
        assertThat(texts(result)).containsExactly("a", "b");
    }

    @Test
    void a_spent_quota_or_a_broken_answer_leave_the_grading_to_the_chat_model() {
        gemini.expect(ExpectedCount.once(), requestTo(URL)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        gemini.expect(ExpectedCount.once(), requestTo(URL)).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        RagResult result = search(new TestSupport.ScoringRetriever(Map.of("a", .9), List.of("a")), List.of(grades("INSUFFICIENT"), grades("SUFFICIENT")));

        assertThat(result.iterations()).isEqualTo(1);
        assertThat(result.confidence()).isEqualTo(Confidence.HIGH);
        gemini.verify();
    }
}
