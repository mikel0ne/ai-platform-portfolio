package io.github.mikel0ne.autoops.rag.rerank;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.request.ResponseFormatType;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchema;
import io.github.mikel0ne.autoops.rag.DocChunk;
import lombok.RequiredArgsConstructor;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** Asks a language model for the order of all the chunks in one call. */
@RequiredArgsConstructor
class GeminiReranker implements Reranker {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ResponseFormat RANKING = ResponseFormat.builder().type(ResponseFormatType.JSON)
            .jsonSchema(JsonSchema.builder().name("Ranking").rootElement(JsonObjectSchema.builder()
                    .addProperty("ranking", JsonArraySchema.builder().items(new JsonIntegerSchema()).build()).required("ranking").build()).build())
            .build();

    private final ChatModel model;
    private final String instructions;

    @Override
    public List<DocChunk> rank(String question, List<DocChunk> chunks) {
        String passages = IntStream.range(0, chunks.size()).mapToObj(i -> passage(i + 1, chunks.get(i))).collect(Collectors.joining("\n\n"));
        String answer = model.chat(ChatRequest.builder().responseFormat(RANKING)
                .messages(SystemMessage.from(instructions), UserMessage.from("Question: " + question + "\n\n" + passages)).build()).aiMessage().text();
        Set<Integer> order = new LinkedHashSet<>();
        for (JsonNode number : ranking(answer)) {
            if (number.asInt() >= 1 && number.asInt() <= chunks.size()) {
                order.add(number.asInt() - 1);
            }
        }
        if (order.isEmpty()) {
            throw new IllegalStateException("the model ranked no chunk");
        }
        // About one answer in twelve leaves some passage out: those go last, in the order of the search.
        IntStream.range(0, chunks.size()).forEach(order::add);
        return order.stream().map(chunks::get).toList();
    }

    private static String passage(int number, DocChunk chunk) {
        return "<passage number=\"" + number + "\">\n" + chunk.title() + " | " + chunk.section() + "\n" + chunk.text() + "\n</passage>";
    }

    private static JsonNode ranking(String answer) {
        try {
            return JSON.readTree(answer == null ? "" : answer).path("ranking");
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("the model did not answer with a ranking", e);
        }
    }
}
