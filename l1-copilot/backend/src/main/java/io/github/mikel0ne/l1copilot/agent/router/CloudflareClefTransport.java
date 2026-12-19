package io.github.mikel0ne.l1copilot.agent.router;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** Cloudflare Workers AI decision models (Clef): one request carries every typed question of the turn. */
public class CloudflareClefTransport implements ClefTransport {

    private static final String URL = "https://api.cloudflare.com/client/v4/accounts/%s/ai/run/@cf/cloudflare/%s";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(15);
    private static final JsonMapper JSON = new JsonMapper();

    private final String accountId;
    private final String apiToken;
    private final RestClient client;

    public CloudflareClefTransport(RouterProperties.Cloudflare cloudflare, RestClient.Builder builder) {
        if (!cloudflare.hasCredentials()) {
            throw new IllegalArgumentException("Cloudflare credentials are required for the Clef router");
        }
        this.accountId = cloudflare.accountId().strip();
        this.apiToken = cloudflare.apiToken().strip();
        this.client = builder.requestFactory(requestFactory()).build();
    }

    @Override
    public JsonNode decide(String model, String state, Map<String, Object> questions) {
        JsonNode response;
        try {
            response = client.post()
                    .uri(URL.formatted(accountId, model))
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(JSON.writeValueAsBytes(requestBody(model, state, questions)))
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RestClientResponseException e) {
            throw new ClefRouterException("Cloudflare answered HTTP " + e.getStatusCode().value());
        } catch (RestClientException e) {
            // The message of a transport error carries the request URL, and with it the account id.
            throw new ClefRouterException("Cloudflare call failed: " + e.getClass().getSimpleName());
        }
        JsonNode result = response == null ? null : response.path("result");
        if (result == null || result.isMissingNode()) {
            throw new ClefRouterException("Cloudflare answer without a result");
        }
        return result;
    }

    static Map<String, Object> requestBody(String model, String state, Map<String, Object> questions) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("state", state);
        body.put("questions", questions);
        return body;
    }

    private static JdkClientHttpRequestFactory requestFactory() {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build());
        factory.setReadTimeout(READ_TIMEOUT);
        return factory;
    }
}
