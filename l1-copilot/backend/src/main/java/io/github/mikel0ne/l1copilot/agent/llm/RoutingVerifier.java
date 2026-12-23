package io.github.mikel0ne.l1copilot.agent.llm;

import io.github.mikel0ne.l1copilot.agent.Intent;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public class RoutingVerifier implements Verifier {

    private final Verifier read;
    private final Verifier action;

    @Override
    public Decision verify(String message, String intent, String focus, Stage stage) {
        // Anything not known to be a read gets the strict judge.
        return Intent.TRACKING.name().equals(intent)
                ? read.verify(message, intent, focus, stage)
                : action.verify(message, intent, focus, stage);
    }
}
