package io.github.mikel0ne.autoops.rag.crag.nodes;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.output.OutputParsingException;
import io.github.mikel0ne.autoops.llm.decision.DecisionModel;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.crag.ChunkVerdict;
import io.github.mikel0ne.autoops.rag.crag.Coverage;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import io.github.mikel0ne.autoops.rag.crag.DecisionGrader;
import io.github.mikel0ne.autoops.rag.crag.llm.GradeResult;
import io.github.mikel0ne.autoops.rag.crag.llm.GradeResult.ChunkGrade;
import io.github.mikel0ne.autoops.rag.crag.llm.GradeResult.PartGrade;
import io.github.mikel0ne.autoops.rag.crag.llm.Grader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GradeNodeTest {

    private static final DecisionGrader CHAT_MODEL_GRADES = new DecisionGrader(DecisionModel.NONE, null);

    private static final DocChunk A = chunk("A");
    private static final DocChunk B = chunk("B");

    private static DocChunk chunk(String text) {
        return new DocChunk(text, "Title", "doc.md", "Section " + text, "", "test", 0.5, "", 0, 0);
    }

    private static CragState state(int iterations) {
        Map<String, Object> data = new HashMap<>();
        data.put("query", "q");
        data.put("candidates", List.of(A, B));
        data.put("iterations", iterations);
        return new CragState(data);
    }

    @Test
    void keeps_sufficient_and_ambiguous_chunks_on_the_terminal_round() {
        var node = new GradeNode(CHAT_MODEL_GRADES, (q, c) -> new GradeResult(
                List.of(new ChunkGrade(1, ChunkVerdict.SUFFICIENT), new ChunkGrade(2, ChunkVerdict.INSUFFICIENT)),
                List.of()), 0, 0.5);

        Map<String, Object> out = node.apply(state(0));

        assertThat(out).containsEntry("sufficient", true);
        assertThat(out.get("candidates")).isEqualTo(List.of(A));
        assertThat(out.get("coverage")).isEqualTo(List.of(Coverage.COVERED));
    }

    @Test
    void a_question_with_an_unanswered_part_is_not_sufficient_and_says_what_is_missing() {
        var node = new GradeNode(CHAT_MODEL_GRADES, (q, c) -> new GradeResult(
                List.of(new ChunkGrade(1, ChunkVerdict.SUFFICIENT)),
                List.of(new PartGrade("memory", Coverage.COVERED), new PartGrade("holidays", Coverage.NOT_COVERED))), 2, 0.5);

        Map<String, Object> out = node.apply(state(0));

        assertThat(out).containsEntry("sufficient", false);
        assertThat(out.get("coverage")).isEqualTo(List.of(Coverage.COVERED, Coverage.NOT_COVERED));
        assertThat(out.get("missingParts")).isEqualTo(List.of("holidays"));
        assertThat(out.get("candidates")).isEqualTo(List.of(A, B));
    }

    @Test
    void a_part_is_never_better_covered_than_the_best_chunk() {
        var node = new GradeNode(CHAT_MODEL_GRADES, (q, c) -> new GradeResult(
                List.of(new ChunkGrade(1, ChunkVerdict.AMBIGUOUS), new ChunkGrade(2, ChunkVerdict.INSUFFICIENT)),
                List.of(new PartGrade("q", Coverage.COVERED))), 0, 0.5);

        Map<String, Object> out = node.apply(state(0));

        assertThat(out).containsEntry("sufficient", false);
        assertThat(out.get("coverage")).isEqualTo(List.of(Coverage.PARTIAL));
    }

    @Test
    void a_round_that_rejects_everything_does_not_undo_an_earlier_partial_answer() {
        var node = new GradeNode(CHAT_MODEL_GRADES, (q, c) -> new GradeResult(List.of(), List.of(new PartGrade("q", Coverage.NOT_COVERED))), 2, 0.5);

        Map<String, Object> retry = node.apply(afterPartialRound(1));
        Map<String, Object> last = node.apply(afterPartialRound(2));

        assertThat(retry).containsEntry("sufficient", false).doesNotContainKeys("judgedCandidates", "judgedCoverage");
        assertThat(last).containsEntry("sufficient", false);
        assertThat(last.get("candidates")).isEqualTo(List.of(A));
        assertThat(last.get("coverage")).isEqualTo(List.of(Coverage.PARTIAL));
    }

    private static CragState afterPartialRound(int iterations) {
        Map<String, Object> data = new HashMap<>(state(iterations).data());
        data.put("judgedCandidates", List.of(A));
        data.put("judgedCoverage", List.of(Coverage.PARTIAL));
        return new CragState(data);
    }

    @Test
    void chunks_missing_from_the_grading_count_as_insufficient() {
        var node = new GradeNode(CHAT_MODEL_GRADES, (q, c) -> new GradeResult(List.of(), null), 0, 0.5);

        Map<String, Object> out = node.apply(state(0));

        assertThat(out).containsEntry("sufficient", false);
        assertThat(out.get("candidates")).isEqualTo(List.of());
        assertThat(out.get("coverage")).isEqualTo(List.of(Coverage.NOT_COVERED));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{}", "null"})
    void an_empty_answer_of_the_grading_model_degrades_like_an_unparseable_one(String text) {
        var node = new GradeNode(CHAT_MODEL_GRADES, AiServices.create(Grader.class, answering(text)), 0, 0.5);

        Map<String, Object> out = node.apply(state(0));

        assertThat(out).containsEntry("sufficient", false).containsEntry("ungraded", true).doesNotContainKey("judgedCandidates");
        assertThat(out.get("coverage")).isEqualTo(List.of(Coverage.PARTIAL));
    }

    @Test
    void a_grading_model_that_answers_without_text_does_not_fail_the_search() {
        var node = new GradeNode(CHAT_MODEL_GRADES, AiServices.create(Grader.class, answering(null)), 0, 0.5);

        assertThat(node.apply(state(0))).containsEntry("sufficient", false);
    }

    private static ChatModel answering(String text) {
        return new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                return ChatResponse.builder().aiMessage(AiMessage.builder().text(text).build()).build();
            }
        };
    }

    @Test
    void unparseable_grading_is_retried_while_rounds_are_left_and_then_leaves_the_documents_unjudged() {
        var node = new GradeNode(CHAT_MODEL_GRADES, (q, c) -> {
            throw new OutputParsingException("not json", new IllegalArgumentException("unexpected token"));
        }, 1, 0.5);

        Map<String, Object> first = node.apply(state(0));
        Map<String, Object> last = node.apply(state(1));

        assertThat(first).containsEntry("sufficient", false).doesNotContainKey("ungraded");
        assertThat(first.get("coverage")).isEqualTo(List.of(Coverage.NOT_COVERED));
        assertThat(last).containsEntry("ungraded", true);
        assertThat(last.get("coverage")).isEqualTo(List.of(Coverage.PARTIAL));
        assertThat(last.get("candidates")).isEqualTo(List.of(A, B));
    }
}
