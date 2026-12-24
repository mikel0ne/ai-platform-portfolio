package io.github.mikel0ne.l1copilot.agent.router;

import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import io.github.mikel0ne.platform.commons.json.ControlCharTolerantChatModel;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier;

/** The router on the langchain4j chat model: both the system prompt and the allowed answers depend on the conversation state. */
public class GeminiIntentClassifier implements IntentClassifier {

    private static final String USER_MESSAGE = """
            <historial_no_fiable>
            %s
            </historial_no_fiable>

            MENSAJE ACTUAL DEL USUARIO:
            %s

            %s""";

    private final ChatModel model;
    private final IntentPromptAssembler assembler;

    public GeminiIntentClassifier(ChatModel chatModel, IntentPromptAssembler assembler) {
        this.model = new ControlCharTolerantChatModel(chatModel);
        this.assembler = assembler;
    }

    @Override
    public RouterDecision classify(String message, String currentIntent, String awaiting, String candidates,
                                   String focusOrder, String history) {
        RouterOutputContract contract = RouterOutputContract.of(IntentPromptAssembler.shapeOf(awaiting, candidates, focusOrder));
        String answer = model.chat(ChatRequest.builder()
                .messages(SystemMessage.from(assembler.assemble(currentIntent, awaiting, candidates, focusOrder)),
                        UserMessage.from(USER_MESSAGE.formatted(history, message, contract.inWords())))
                .responseFormat(contract.responseFormat())
                .build()).aiMessage().text();
        return RouterOutputContract.parse(answer);
    }
}
