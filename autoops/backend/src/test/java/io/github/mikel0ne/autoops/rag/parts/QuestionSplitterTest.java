package io.github.mikel0ne.autoops.rag.parts;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.github.mikel0ne.autoops.config.PromptLoader;
import io.github.mikel0ne.autoops.llm.decision.DecisionModel;
import io.github.mikel0ne.autoops.llm.decision.GeminiDecisionClient;
import io.github.mikel0ne.autoops.llm.decision.TracedDecisionModel;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTestTracing;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class QuestionSplitterTest {

    private static final String URL = "https://generativelanguage.googleapis.com/v1beta/decisions";
    private static final String INDEPENDENT = "¿Qué puerto usa Postgres y cuántos días guarda Loki los logs?";
    private static final String DEPENDENT = "¿Qué hace el reordenador y cuándo se usa?";

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer gemini = MockRestServiceServer.bindTo(builder).build();
    private final DecisionModel decisions = new TracedDecisionModel(new GeminiDecisionClient("key", "gemini-decision-1", builder), "gemini-decision-1",
            LangfuseTestTracing.noop());
    private final List<String> written = new ArrayList<>();
    private String writes = "no debe usarse\nno debe usarse tampoco";

    private List<String> parts(DecisionModel model, String question) {
        ChatModel chat = new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                written.add(UserMessage.findLast(request.messages()).orElseThrow().singleText());
                if (writes == null) {
                    throw new RateLimitException("quota exceeded");
                }
                return ChatResponse.builder().aiMessage(AiMessage.from(writes)).build();
            }
        };
        return new QuestionSplitter(model, () -> chat, new PromptLoader().load("rag_split.txt"),
                new QuestionPartsProperties("gemini-decision-1", Duration.ofSeconds(3), 0.6, 0.5, "gemini-3.1-flash-lite")).parts(question);
    }

    private void decides(String answers) {
        gemini.expect(requestTo(URL)).andRespond(withSuccess("{\"answers\":{" + answers + "}}", MediaType.APPLICATION_JSON));
    }

    private static String yes(String id, double probability) {
        return "\"" + id + "\":{\"probabilities\":{\"YES\":" + probability + "}}";
    }

    private static String several(double probability) {
        return "\"kind\":{\"probabilities\":{\"SEVERAL\":" + probability + "}}";
    }

    @Test
    void pieces_that_are_understood_alone_are_searched_as_cut_without_a_chat_model() {
        gemini.expect(requestTo(URL))
                .andExpect(jsonPath("$.questions.needs0.instructions").value(containsString("«¿Qué puerto usa Postgres»")))
                .andExpect(jsonPath("$.questions.needs1.instructions").value(containsString("«cuántos días guarda Loki los logs?»")))
                .andRespond(withSuccess("{\"answers\":{" + yes("needs0", .1) + "," + yes("needs1", .5) + "}}", MediaType.APPLICATION_JSON));

        assertThat(parts(decisions, INDEPENDENT)).containsExactly("¿Qué puerto usa Postgres", "cuántos días guarda Loki los logs?");
        assertThat(written).isEmpty();
    }

    @Test
    void pieces_that_need_the_rest_of_the_question_are_written_by_the_chat_model() {
        decides(yes("needs0", .1) + "," + yes("needs1", .6));
        writes = "¿Qué hace el reordenador?\n\n¿Cuándo se usa el reordenador?";

        assertThat(parts(decisions, DEPENDENT)).containsExactly("¿Qué hace el reordenador?", "¿Cuándo se usa el reordenador?");
        assertThat(written).singleElement().asString().contains(DEPENDENT);
    }

    @Test
    void what_code_does_not_cut_is_split_only_if_the_decision_model_sees_several_questions() {
        decides(several(.59));
        assertThat(parts(decisions, "Explica el puerto y el formato de los logs")).containsExactly("Explica el puerto y el formato de los logs");
        assertThat(written).isEmpty();

        gemini.reset();
        decides(several(.6));
        writes = "Explica el puerto de los logs\nExplica el formato de los logs";
        assertThat(parts(decisions, "Explica el puerto y el formato de los logs")).hasSize(2);
    }

    @Test
    void a_piece_too_short_to_be_a_question_is_not_cut_off() {
        decides(several(.1));
        decides(several(.1));

        assertThat(parts(DecisionModel.NONE, "¿Qué es una probe?")).containsExactly("¿Qué es una probe?");
        writes = "una sola";
        assertThat(parts(decisions, "¿Usamos service mesh? ¿Por qué?")).containsExactly("¿Usamos service mesh? ¿Por qué?");
    }

    @Test
    void what_exceeds_three_parts_shares_the_last_search_instead_of_being_dropped() {
        decides(several(.9));
        writes = "a\nb\nc\nd";

        assertThat(parts(decisions, "Explica a, b, c y d")).containsExactly("a", "b", "c d");
    }

    @Test
    void a_model_that_explains_itself_instead_of_splitting_is_ignored() {
        decides(several(.9));
        writes = "Veamos.\nLa pregunta pide\nvarias cosas.\nPrimero a.\nDespués b.\nAsí queda.";

        assertThat(parts(decisions, "Explica a y b")).containsExactly("Explica a y b");
    }

    @Test
    void whatever_fails_the_question_is_searched_whole() {
        gemini.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        gemini.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        writes = null;

        assertThat(parts(decisions, "¿Qué es una probe?")).containsExactly("¿Qué es una probe?");
        assertThat(written).isEmpty();
        assertThat(parts(decisions, DEPENDENT)).containsExactly(DEPENDENT);
        assertThat(written).hasSize(1);
    }
}
