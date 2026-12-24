package io.github.mikel0ne.l1copilot.agent.llm;

public record ResponderInput(
        String intent,
        String awaiting,
        String toolResult,
        String message,
        boolean cardsShown,
        String orderContext,
        String treatment,
        boolean tentative,
        String history) {
}
