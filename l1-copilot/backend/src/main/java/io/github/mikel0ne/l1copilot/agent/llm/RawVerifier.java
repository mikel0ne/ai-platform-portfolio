package io.github.mikel0ne.l1copilot.agent.llm;

public interface RawVerifier {

    String verify(String message, String intent, String focus);
}
