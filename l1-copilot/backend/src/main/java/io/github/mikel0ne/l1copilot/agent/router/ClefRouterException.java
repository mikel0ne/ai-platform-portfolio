package io.github.mikel0ne.l1copilot.agent.router;

import dev.langchain4j.exception.LangChain4jException;

// A LangChain4jException so a failed Clef router takes the same unavailable-model path as a failed Gemini router.
public class ClefRouterException extends LangChain4jException {

    public ClefRouterException(String message) {
        super(message);
    }
}
