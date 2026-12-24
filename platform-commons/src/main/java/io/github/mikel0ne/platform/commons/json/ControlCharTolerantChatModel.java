package io.github.mikel0ne.platform.commons.json;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;

import java.util.Set;
import java.util.function.UnaryOperator;

/** Repairs the raw line breaks models sometimes leave inside JSON strings, which the structured-output parser rejects. */
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public class ControlCharTolerantChatModel implements ChatModel {

    private final ChatModel delegate;
    private final UnaryOperator<String> repair;

    public ControlCharTolerantChatModel(ChatModel delegate) {
        this(delegate, JsonText::sanitize);
    }

    /** For answers made of keys, enums and numbers, where a line break only ever splits a token. */
    public static ControlCharTolerantChatModel joining(ChatModel delegate) {
        return new ControlCharTolerantChatModel(delegate, JsonText::joined);
    }

    @Override
    public ChatResponse doChat(ChatRequest request) {
        ChatResponse response = delegate.chat(request);
        String text = response.aiMessage().text();
        if (!JsonText.hasObject(text)) {
            return response;
        }
        return ChatResponse.builder()
                .aiMessage(AiMessage.from(repair.apply(text)))
                .metadata(response.metadata())
                .build();
    }

    @Override
    public Set<Capability> supportedCapabilities() {
        return delegate.supportedCapabilities();
    }
}
