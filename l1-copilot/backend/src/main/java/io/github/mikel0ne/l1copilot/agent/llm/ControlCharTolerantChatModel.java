package io.github.mikel0ne.l1copilot.agent.llm;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.RequiredArgsConstructor;

import java.util.Set;

/** Escapes the raw line breaks models sometimes leave inside JSON strings, which the structured-output parser rejects. */
@RequiredArgsConstructor
public class ControlCharTolerantChatModel implements ChatModel {

    private final ChatModel delegate;

    @Override
    public ChatResponse doChat(ChatRequest request) {
        ChatResponse response = delegate.chat(request);
        String text = response.aiMessage().text();
        if (!DecisionParser.hasJsonObject(text)) {
            return response;
        }
        return ChatResponse.builder()
                .aiMessage(AiMessage.from(DecisionParser.sanitize(text)))
                .metadata(response.metadata())
                .build();
    }

    @Override
    public Set<Capability> supportedCapabilities() {
        return delegate.supportedCapabilities();
    }
}
