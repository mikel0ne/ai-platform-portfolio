package io.github.mikel0ne.l1copilot.agent.llm;

import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

public interface ActionRawVerifier {

    @SystemMessage(fromResource = "/prompts/action_verifier.txt")
    @UserMessage("{{turn}}")
    String verify(@V("turn") String turn);
}
