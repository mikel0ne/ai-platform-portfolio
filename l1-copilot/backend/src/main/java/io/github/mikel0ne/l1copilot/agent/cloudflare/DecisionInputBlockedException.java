package io.github.mikel0ne.l1copilot.agent.cloudflare;

/** The provider's own safety filter refused to read the input, so there are no answers. */
public class DecisionInputBlockedException extends DecisionTransportException {

    public DecisionInputBlockedException(String message) {
        super(message);
    }
}
