package io.github.mikel0ne.l1copilot.agent.router;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import io.github.mikel0ne.l1copilot.agent.llm.ControlCharTolerantChatModel;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier;

/** The router on the langchain4j chat model: the system prompt is assembled for the conversation state, then sent. */
public class GeminiIntentClassifier implements IntentClassifier {

    /** langchain4j has no conditionals, so the service takes the system prompt already assembled. */
    public interface Llm {

        @SystemMessage("{{system}}")
        @UserMessage("""
                <historial_no_fiable>
                {{history}}
                </historial_no_fiable>

                MENSAJE ACTUAL DEL USUARIO:
                {{message}}
                """)
        RouterDecision classify(@V("system") String system, @V("message") String message,
                                @V("history") String history);
    }

    private final Llm llm;
    private final IntentPromptAssembler assembler;

    public GeminiIntentClassifier(ChatModel chatModel, IntentPromptAssembler assembler) {
        this.llm = AiServices.create(Llm.class, new ControlCharTolerantChatModel(chatModel));
        this.assembler = assembler;
    }

    @Override
    public RouterDecision classify(String message, String currentIntent, String awaiting, String candidates,
                                   String focusOrder, String history) {
        return llm.classify(assembler.assemble(currentIntent, awaiting, candidates, focusOrder), message, history);
    }
}
