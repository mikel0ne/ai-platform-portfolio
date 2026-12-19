package io.github.mikel0ne.l1copilot.agent.router;

import tools.jackson.databind.JsonNode;

import java.util.Map;

public interface ClefTransport {

    /** Sends one decision request and returns its "result": the answers by question id and the usage. */
    JsonNode decide(String model, String state, Map<String, Object> questions);
}
