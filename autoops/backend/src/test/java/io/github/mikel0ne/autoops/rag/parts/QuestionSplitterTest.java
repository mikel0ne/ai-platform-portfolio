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
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class QuestionSplitterTest {

    private static final String URL = "https://generativelanguage.googleapis.com/v1beta/decisions";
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
                new QuestionPartsProperties("gemini-decision-1", Duration.ofSeconds(3), 0.6, "gemini-3.1-flash-lite")).parts(question);
    }

    private void decides(String answers) {
        gemini.expect(requestTo(URL)).andRespond(withSuccess("{\"answers\":{" + answers + "}}", MediaType.APPLICATION_JSON));
    }

    private static String several(double probability) {
        return "\"kind\":{\"probabilities\":{\"SEVERAL\":" + probability + "}}";
    }

    @Test
    void the_chat_model_writes_the_parts_of_a_question_that_asks_for_several_things() {
        gemini.expect(requestTo(URL))
                .andExpect(jsonPath("$.input").value("PREGUNTA:\n" + DEPENDENT + "\n"))
                .andExpect(jsonPath("$.questions.kind.criteria.SEVERAL").exists())
                .andRespond(withSuccess("{\"answers\":{" + several(.6) + "}}", MediaType.APPLICATION_JSON));
        writes = "¿Qué hace el reordenador?\n\n¿Cuándo se usa el reordenador?";

        assertThat(parts(decisions, DEPENDENT)).containsExactly("¿Qué hace el reordenador?", "¿Cuándo se usa el reordenador?");
        assertThat(written).singleElement().asString().contains(DEPENDENT);
        gemini.verify();
    }

    @Test
    void only_the_decision_model_says_whether_a_question_is_split_however_it_is_punctuated() {
        decides(several(.59));

        assertThat(parts(decisions, "¿Usamos service mesh? ¿Por qué?")).containsExactly("¿Usamos service mesh? ¿Por qué?");
        assertThat(written).isEmpty();
    }

    @Test
    void without_a_decision_model_the_question_is_searched_whole() {
        assertThat(parts(DecisionModel.NONE, DEPENDENT)).containsExactly(DEPENDENT);
        assertThat(written).isEmpty();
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
    void if_either_model_fails_the_question_is_searched_whole() {
        gemini.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        decides(several(.9));
        writes = null;

        assertThat(parts(decisions, DEPENDENT)).containsExactly(DEPENDENT);
        assertThat(written).isEmpty();
        assertThat(parts(decisions, DEPENDENT)).containsExactly(DEPENDENT);
        assertThat(written).hasSize(1);
    }
}
