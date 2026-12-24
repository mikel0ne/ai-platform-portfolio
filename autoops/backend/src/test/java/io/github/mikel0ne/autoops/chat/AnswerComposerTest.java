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

import static org.assertj.core.api.Assertions.assertThat;

class AnswerComposerTest {

    private final PromptLoader prompts = new PromptLoader();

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
    void without_a_model_to_write_it_points_at_the_documents_found() {
        ChatModel down = new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                throw new RateLimitException("quota exceeded");
            }
        };
        var composer = new AnswerComposer(provider(down), prompts, LangfuseTestTracing.noop());
        var rag = new RagResult(List.of(chunk("contenido", 0.9)), 0, Confidence.LOW, List.of());

        assertThat(composer.compose("¿qué probes hay?", rag)).isEqualTo(AnswerComposer.NO_WRITER);
    }

    @Test
    void high_confidence_has_no_warning() {
        var chat = new CapturingChatModel();
        var composer = new AnswerComposer(provider(chat), prompts, LangfuseTestTracing.noop());
        var rag = new RagResult(List.of(chunk("contenido bueno", 0.9)), 0, Confidence.HIGH, List.of());

        String answer = composer.compose("¿qué probes hay?", rag);

        assertThat(answer).isEqualTo("respuesta redactada");
        assertThat(chat.lastPrompt).doesNotContain("AVISO");
    }

    @Test
    void medium_confidence_warns_about_partial_coverage() {
        var chat = new CapturingChatModel();
        var composer = new AnswerComposer(provider(chat), prompts, LangfuseTestTracing.noop());
        var rag = new RagResult(List.of(chunk("solo cubre una parte", 0.7)), 1, Confidence.MEDIUM, List.of());

        composer.compose("pregunta compuesta", rag);

        assertThat(chat.lastPrompt).contains("AVISO").contains("cubre una parte");
    }

    @Test
    void low_confidence_warns_at_start_and_end() {
        var chat = new CapturingChatModel();
        var composer = new AnswerComposer(provider(chat), prompts, LangfuseTestTracing.noop());
        var rag = new RagResult(List.of(chunk("tangencial", 0.4)), 2, Confidence.LOW, List.of());

        composer.compose("pregunta dudosa", rag);

        assertThat(chat.lastPrompt).contains("AVISO").contains("PRINCIPIO").contains("FINAL");
    }

    @Test
    void no_confidence_abstains_without_showing_the_discarded_chunks_to_the_writer() {
        var chat = new CapturingChatModel();
        var composer = new AnswerComposer(provider(chat), prompts, LangfuseTestTracing.noop());
        var rag = new RagResult(List.of(), 2, Confidence.NONE, List.of(chunk("evaluado como no relevante", 0.3)));

        String answer = composer.compose("consulta rara", rag);

        assertThat(answer).isEqualTo(AnswerComposer.NOT_COVERED);
        assertThat(chat.lastPrompt).isNull();
    }

    @Test
    void refuses_without_calling_the_llm_when_nothing_was_found() {
        var chat = new CapturingChatModel();
        var composer = new AnswerComposer(provider(chat), prompts, LangfuseTestTracing.noop());
        var rag = RagResult.empty(0);

        String answer = composer.compose("consulta sin nada", rag);

        assertThat(answer).isEqualTo(AnswerComposer.NOT_COVERED);
        assertThat(chat.lastPrompt).isNull();
    }

    @Test
    void abstains_in_the_language_of_the_question() {
        var composer = new AnswerComposer(provider(new CapturingChatModel()), prompts, LangfuseTestTracing.noop());

        assertThat(composer.compose("What is the price of the enterprise plan?", RagResult.empty(0))).isEqualTo(AnswerComposer.NOT_COVERED_ENGLISH);
        assertThat(composer.compose("¿Cuánto cuesta el plan enterprise?", RagResult.empty(0))).isEqualTo(AnswerComposer.NOT_COVERED);
        assertThat(composer.compose("database \"orders\" does not exist", RagResult.empty(0))).isEqualTo(AnswerComposer.NOT_COVERED);
    }

    @Test
    void the_writer_sees_which_project_each_fragment_belongs_to() {
        var chat = new CapturingChatModel();
        var composer = new AnswerComposer(provider(chat), prompts, LangfuseTestTracing.noop());

        composer.compose("¿qué límite tiene L1?", new RagResult(List.of(chunk("1Gi", 0.9)), 0, Confidence.HIGH, List.of()));

        assertThat(chat.lastPrompt).contains("[1] fuente.md · section\n1Gi").contains("en el idioma en que está escrita la pregunta");
    }
}
