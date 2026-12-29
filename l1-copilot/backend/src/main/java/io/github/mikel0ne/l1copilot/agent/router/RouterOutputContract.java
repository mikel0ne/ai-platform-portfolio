package io.github.mikel0ne.l1copilot.agent.router;

import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.request.ResponseFormatType;
import dev.langchain4j.model.chat.request.json.JsonAnyOfSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNullSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchema;
import dev.langchain4j.service.output.OutputParsingException;
import io.github.mikel0ne.l1copilot.agent.Confirmation;
import io.github.mikel0ne.l1copilot.agent.Intent;
import io.github.mikel0ne.l1copilot.agent.Navigation;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier.RouterDecision;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.Arrays;
import java.util.List;

/**
 * The only answers the router may give in a conversation state. The model gets them as a schema it cannot leave, and in
 * words for the models that ignore schemas. YES only exists while a confirmation is pending.
 */
record RouterOutputContract(List<String> confirmations) {

    private static final List<String> INTENTS = Arrays.stream(Intent.values()).filter(i -> i != Intent.NONE).map(Enum::name).toList();
    private static final List<String> NAVIGATIONS = Arrays.stream(Navigation.values()).map(Enum::name).toList();
    private static final JsonMapper MAPPER = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build();

    static RouterOutputContract of(IntentPromptAssembler.Shape shape) {
        List<Confirmation> allowed = shape.confirming() ? List.of(Confirmation.YES, Confirmation.NO, Confirmation.NONE)
                // Refusing a drafted incident is read from this NO: see AssentGuard.
                : shape.awaiting().preparingTicket() ? List.of(Confirmation.NO, Confirmation.NONE)
                : List.of(Confirmation.NONE);
        return new RouterOutputContract(allowed.stream().map(Enum::name).toList());
    }

    ResponseFormat responseFormat() {
        return ResponseFormat.builder()
                .type(ResponseFormatType.JSON)
                .jsonSchema(JsonSchema.builder().name("RouterDecision").rootElement(JsonObjectSchema.builder()
                        .addEnumProperty("intent", INTENTS)
                        .addProperty("orderId", JsonAnyOfSchema.builder().anyOf(new JsonIntegerSchema(), new JsonNullSchema()).build())
                        .addEnumProperty("confirmation", confirmations)
                        .addEnumProperty("navigation", NAVIGATIONS)
                        .addBooleanProperty("orderRelated")
                        .required("intent", "orderId", "confirmation", "navigation", "orderRelated")
                        .build()).build())
                .build();
    }

    String inWords() {
        return """
                You must answer strictly in the following JSON format: {
                "intent": (type: enum, must be one of %s),
                "orderId": (type: java.lang.Long, or null),
                "confirmation": (type: enum, must be one of %s),
                "navigation": (type: enum, must be one of %s),
                "orderRelated": (type: boolean)
                }""".formatted(INTENTS, confirmations, NAVIGATIONS);
    }

    static RouterDecision parse(String json) {
        if (json == null) {
            throw new OutputParsingException("The router answered without text", null);
        }
        try {
            RouterDecision decision = MAPPER.readValue(json.substring(Math.max(0, json.indexOf('{')), json.lastIndexOf('}') + 1), RouterDecision.class);
            if (decision.intent() == null || decision.intent().isBlank()) {
                throw new OutputParsingException("The router answered without an intent", null);
            }
            // Models that ignore the schema can still say "no order" with a 0.
            return decision.orderId() == null || decision.orderId() > 0 ? decision
                    : new RouterDecision(decision.intent(), null, decision.confirmation(), decision.navigation(), decision.orderRelated());
        } catch (JacksonException | StringIndexOutOfBoundsException e) {
            throw new OutputParsingException("The router did not answer with a decision", e);
        }
    }
}
