package io.github.mikel0ne.autoops.chat;

import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.github.mikel0ne.autoops.config.PromptLoader;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTestTracing;
import io.github.mikel0ne.autoops.rag.Confidence;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.RagResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AnswerComposerTest {

    private final PromptLoader prompts = new PromptLoader();
    private final AnswerJudge acceptingJudge = mock(AnswerJudge.class);

    private static DocChunk chunk(String text, double score) {
        return new DocChunk(text, "Título", "fuente.md", "section", "", "test", score, "doc", 0, 0);
    }

    private static final class CapturingChatModel implements ChatModel {
        String lastPrompt;

        @Override
        public ChatResponse chat(ChatRequest request) {
            lastPrompt = UserMessage.findLast(request.messages()).map(UserMessage::singleText).orElse("");
            return ChatResponse.builder().aiMessage(AiMessage.from("respuesta redactada")).build();
        }
    }

    private static <T> ObjectProvider<T> provider(T value) {
        return new ObjectProvider<>() {
            @Override
            public T getObject(Object... args) {
                return value;
            }

            @Override
            public T getObject() {
                return value;
            }

            @Override
            public T getIfAvailable() {
                return value;
            }

            @Override
            public T getIfUnique() {
                return value;
            }
        };
    }

    @Test
    void without_a_model_to_write_it_says_the_service_is_unavailable_and_lists_nothing() {
        ChatModel down = new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                throw new RateLimitException("quota exceeded");
            }
        };
        var composer = new AnswerComposer(provider(down), prompts, acceptingJudge, LangfuseTestTracing.noop());
        var rag = new RagResult(List.of(chunk("contenido", 0.9)), 0, Confidence.LOW, List.of());

        assertThat(composer.compose("¿qué probes hay?", rag))
                .isEqualTo(new AnswerComposer.Answer(AnswerComposer.UNAVAILABLE, null, List.of(), false, null));
    }

    @Test
    void a_search_whose_grading_failed_is_not_reported_as_uncovered_nor_written() {
        var chat = new CapturingChatModel();
        var composer = new AnswerComposer(provider(chat), prompts, acceptingJudge, LangfuseTestTracing.noop());
        var rag = new RagResult(List.of(chunk("contenido", 0.9)), 0, Confidence.LOW, List.of(), true);

        assertThat(composer.compose("¿qué probes hay?", rag))
                .isEqualTo(new AnswerComposer.Answer(AnswerComposer.UNAVAILABLE, null, List.of(), false, null));
        assertThat(chat.lastPrompt).isNull();
    }

    private AnswerComposer.Answer writtenAs(String text, Confidence confidence) {
        return writtenAs(text, confidence, acceptingJudge);
    }

    private AnswerComposer.Answer writtenAs(String text, Confidence confidence, AnswerJudge judge) {
        return writtenAs(text, "¿qué probes hay?", new RagResult(List.of(chunk("contenido", 0.9)), 0, confidence, List.of()), judge);
    }

    private AnswerComposer.Answer writtenAs(String text, String query, RagResult rag, AnswerJudge judge) {
        ChatModel writer = new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                return ChatResponse.builder().aiMessage(AiMessage.builder().text(text).build()).build();
            }
        };
        var composer = new AnswerComposer(provider(writer), prompts, judge, LangfuseTestTracing.noop());
        return composer.compose(query, rag);
    }

    @Test
    void a_valid_citation_keeps_the_confidence_of_the_search() {
        assertThat(writtenAs("Hay readiness [1].", Confidence.HIGH))
                .isEqualTo(new AnswerComposer.Answer("Hay readiness¹.", Confidence.HIGH, List.of(chunk("contenido", 0.9)), true, null));
        assertThat(writtenAs("Hay readiness [1].", Confidence.MEDIUM).confidence()).isEqualTo(Confidence.MEDIUM);
    }

    @Test
    void an_answer_that_cites_nothing_is_not_backed() {
        assertThat(writtenAs("Hay readiness.", Confidence.HIGH).confidence()).isEqualTo(Confidence.LOW);
    }

    @Test
    void a_citation_of_a_fragment_that_does_not_exist_does_not_back_the_answer() {
        assertThat(writtenAs("Hay readiness [7].", Confidence.HIGH))
                .isEqualTo(new AnswerComposer.Answer("Hay readiness.", Confidence.LOW, List.of(), false, null));
    }

    @Test
    void an_answer_the_judge_doubts_is_shown_whole_with_low_confidence_and_the_reason() {
        for (Doubt doubt : Doubt.values()) {
            AnswerJudge judge = mock(AnswerJudge.class);
            when(judge.doubt("¿qué probes hay?", List.of(), List.of(chunk("contenido", 0.9)), "Hay readiness.")).thenReturn(Optional.of(doubt));

            assertThat(writtenAs("Hay readiness [1].", Confidence.HIGH, judge))
                    .isEqualTo(new AnswerComposer.Answer("Hay readiness¹.", Confidence.LOW, List.of(chunk("contenido", 0.9)), true, doubt));
        }
    }

    @Test
    void the_judge_gets_the_parts_the_search_split_the_question_into() {
        AnswerJudge judge = mock(AnswerJudge.class);
        List<String> parts = List.of("¿qué probes hay?", "¿qué puerto usan?");
        when(judge.doubt("¿qué probes hay y qué puerto usan?", parts, List.of(chunk("contenido", 0.9)), "Hay readiness.")).thenReturn(Optional.of(Doubt.UNANSWERED));
        var rag = new RagResult(List.of(chunk("contenido", 0.9)), 0, Confidence.HIGH, List.of(), false, parts);

        assertThat(writtenAs("Hay readiness [1].", "¿qué probes hay y qué puerto usan?", rag, judge).doubt()).isEqualTo(Doubt.UNANSWERED);
    }

    @Test
    void the_judge_is_not_asked_when_it_cannot_change_the_confidence() {
        AnswerJudge judge = mock(AnswerJudge.class);

        writtenAs("Hay readiness.", Confidence.HIGH, judge);
        writtenAs("[0] No consta.", Confidence.HIGH, judge);
        writtenAs("Hay readiness [1].", Confidence.LOW, judge);

        verifyNoInteractions(judge);
    }

    @Test
    void an_empty_answer_of_the_writer_is_an_unavailable_service() {
        assertThat(writtenAs(null, Confidence.HIGH))
                .isEqualTo(new AnswerComposer.Answer(AnswerComposer.UNAVAILABLE, null, List.of(), false, null));
    }

    @Test
    void a_writer_that_declines_leaves_no_confidence_and_no_sources() {
        assertThat(writtenAs("[0] La documentación interna no cubre esto [1].", Confidence.HIGH))
                .isEqualTo(new AnswerComposer.Answer("La documentación interna no cubre esto.", Confidence.NONE, List.of(), false, null));
        assertThat(writtenAs("[0]", Confidence.HIGH))
                .isEqualTo(new AnswerComposer.Answer(AnswerComposer.NOT_COVERED, Confidence.NONE, List.of(), false, null));
    }

    @Test
    void the_abstention_of_the_grader_lists_no_sources() {
        var composer = new AnswerComposer(provider(new CapturingChatModel()), prompts, acceptingJudge, LangfuseTestTracing.noop());
        var rag = new RagResult(List.of(), 2, Confidence.NONE, List.of(chunk("descartado", 0.3)));

        assertThat(composer.compose("consulta rara", rag).sources()).isEmpty();
    }

    @Test
    void high_confidence_has_no_warning() {
        var chat = new CapturingChatModel();
        var composer = new AnswerComposer(provider(chat), prompts, acceptingJudge, LangfuseTestTracing.noop());
        var rag = new RagResult(List.of(chunk("contenido bueno", 0.9)), 0, Confidence.HIGH, List.of());

        String answer = composer.compose("¿qué probes hay?", rag).text();

        assertThat(answer).isEqualTo("respuesta redactada");
        assertThat(chat.lastPrompt).doesNotContain("AVISO");
    }

    @Test
    void medium_confidence_warns_about_partial_coverage() {
        var chat = new CapturingChatModel();
        var composer = new AnswerComposer(provider(chat), prompts, acceptingJudge, LangfuseTestTracing.noop());
        var rag = new RagResult(List.of(chunk("solo cubre una parte", 0.7)), 1, Confidence.MEDIUM, List.of());

        composer.compose("pregunta compuesta", rag);

        assertThat(chat.lastPrompt).contains("AVISO").contains("cubre una parte");
    }

    @Test
    void low_confidence_warns_at_start_and_end() {
        var chat = new CapturingChatModel();
        var composer = new AnswerComposer(provider(chat), prompts, acceptingJudge, LangfuseTestTracing.noop());
        var rag = new RagResult(List.of(chunk("tangencial", 0.4)), 2, Confidence.LOW, List.of());

        composer.compose("pregunta dudosa", rag);

        assertThat(chat.lastPrompt).contains("AVISO").contains("PRINCIPIO").contains("FINAL");
    }

    @Test
    void no_confidence_abstains_without_showing_the_discarded_chunks_to_the_writer() {
        var chat = new CapturingChatModel();
        var composer = new AnswerComposer(provider(chat), prompts, acceptingJudge, LangfuseTestTracing.noop());
        var rag = new RagResult(List.of(), 2, Confidence.NONE, List.of(chunk("evaluado como no relevante", 0.3)));

        String answer = composer.compose("consulta rara", rag).text();

        assertThat(answer).isEqualTo(AnswerComposer.NOT_COVERED);
        assertThat(chat.lastPrompt).isNull();
    }

    @Test
    void refuses_without_calling_the_llm_when_nothing_was_found() {
        var chat = new CapturingChatModel();
        var composer = new AnswerComposer(provider(chat), prompts, acceptingJudge, LangfuseTestTracing.noop());
        var rag = RagResult.empty(0);

        String answer = composer.compose("consulta sin nada", rag).text();

        assertThat(answer).isEqualTo(AnswerComposer.NOT_COVERED);
        assertThat(chat.lastPrompt).isNull();
    }

    @Test
    void abstains_in_spanish_whatever_the_language_of_the_question() {
        var composer = new AnswerComposer(provider(new CapturingChatModel()), prompts, acceptingJudge, LangfuseTestTracing.noop());

        assertThat(composer.compose("What is the price of the enterprise plan?", RagResult.empty(0)).text()).isEqualTo(AnswerComposer.NOT_COVERED);
        assertThat(composer.compose("¿Cuánto cuesta el plan enterprise?", RagResult.empty(0)).text()).isEqualTo(AnswerComposer.NOT_COVERED);
        assertThat(composer.compose("database \"orders\" does not exist", RagResult.empty(0)).text()).isEqualTo(AnswerComposer.NOT_COVERED);
    }

    @Test
    void the_writer_sees_which_project_each_fragment_belongs_to() {
        var chat = new CapturingChatModel();
        var composer = new AnswerComposer(provider(chat), prompts, acceptingJudge, LangfuseTestTracing.noop());

        composer.compose("¿qué límite tiene L1?", new RagResult(List.of(chunk("1Gi", 0.9)), 0, Confidence.HIGH, List.of()));

        assertThat(chat.lastPrompt).contains("[1] fuente.md · section\n1Gi").contains("Responde en español");
    }
}
