package io.github.mikel0ne.l1copilot.agent.llm;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;

public interface Responder {

    String write(ResponderInput input);

    static Responder over(ChatModel model) {
        ResponderTemplate template = AiServices.create(ResponderTemplate.class, model);
        return input -> template.write(input.intent(), input.awaiting(), input.toolResult(), input.message(),
                input.cardsShown(), input.orderContext(), input.treatment(), input.tentative(), input.history());
    }
}
