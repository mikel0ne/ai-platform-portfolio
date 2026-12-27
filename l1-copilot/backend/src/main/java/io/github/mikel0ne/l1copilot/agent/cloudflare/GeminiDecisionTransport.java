package io.github.mikel0ne.l1copilot.agent.cloudflare;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/** Gemini Decisions API: the same typed questions as Clef, with the shared context in "input". */
public class GeminiDecisionTransport implements DecisionTransport {

    private static final String URL = "https://generativelanguage.googleapis.com/v1beta/decisions";
    private static final String BLOCKED = "Input blocked";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(15);
    private static final JsonMapper JSON = new JsonMapper();

    private final String apiKey;
    private final RestClient client;

    public GeminiDecisionTransport(String apiKey, Supplier<RestClient.Builder> builder) {
        if (StringUtils.hasText(apiKey)) {
            this.apiKey = apiKey.strip();
            JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                    HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build());
            factory.setReadTimeout(READ_TIMEOUT);
            this.client = builder.get().requestFactory(factory).build();
        } else {
            this.apiKey = null;
            this.client = null;
        }
    }

    @Override
    public boolean isConfigured() {
        return client != null;
    }

    @Override
    public JsonNode decide(String model, String state, Map<String, Object> questions) {
        if (client == null) {
            throw new DecisionTransportException("GEMINI_API_KEY is not configured");
        }
        JsonNode response;
        try {
            response = client.post()
                    .uri(URL)
                    .header("x-goog-api-key", apiKey)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body(JSON.writeValueAsBytes(requestBody(model, state, questions)))
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RestClientResponseException e) {
            throw failure(e.getStatusCode().value(), e.getResponseBodyAsString());
        } catch (RestClientException e) {
            throw new DecisionTransportException("Gemini decision call failed: " + e.getClass().getSimpleName());
        }
        if (response == null || response.path("answers").isMissingNode()) {
            throw new DecisionTransportException("Gemini decision answer without answers");
        }
        return withInputTokens(response);
    }

    static DecisionTransportException failure(int status, String body) {
        return status == 400 && body != null && body.contains(BLOCKED)
                ? new DecisionInputBlockedException("Gemini refused the input")
                : new DecisionTransportException("Gemini answered HTTP " + status);
    }

    static Map<String, Object> requestBody(String model, String state, Map<String, Object> questions) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("input", state);
        body.put("questions", questions);
        return body;
    }

    static JsonNode withInputTokens(JsonNode response) {
        if (response.path("usage") instanceof ObjectNode usage && usage.path("total_input_tokens").isNumber()) {
            usage.put("input_tokens", usage.path("total_input_tokens").asLong());
        }
        return response;
    }
}
