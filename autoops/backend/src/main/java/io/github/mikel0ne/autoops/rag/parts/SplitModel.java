package io.github.mikel0ne.autoops.rag.parts;

import dev.langchain4j.model.chat.ChatModel;

// Not a ChatModel itself, so that injecting the chat model stays unambiguous.
public record SplitModel(ChatModel chat) {
}
