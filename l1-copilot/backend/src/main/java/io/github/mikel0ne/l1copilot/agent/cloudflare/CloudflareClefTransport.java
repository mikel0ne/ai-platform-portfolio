package io.github.mikel0ne.l1copilot.agent.cloudflare;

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
import java.util.function.Supplier;

/** Cloudflare Workers AI decision models (Clef), shared by the safety judge and the verifier. */
public class CloudflareClefTransport implements DecisionTransport {

    private static final String URL = "https://api.cloudflare.com/client/v4/accounts/%s/ai/run/@cf/cloudflare/%s";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(15);
    private static final JsonMapper JSON = new JsonMapper();

    private final String accountId;
    private final String apiToken;
    private final RestClient client;

    /** The builder is only asked for when there are credentials, so a start without them needs no HTTP stack. */
    public CloudflareClefTransport(CloudflareProperties properties, Supplier<RestClient.Builder> builder) {
        if (properties.hasCredentials()) {
            this.accountId = properties.accountId().strip();
            this.apiToken = properties.apiToken().strip();
            this.client = builder.get().requestFactory(requestFactory()).build();
        } else {
            this.accountId = null;
            this.apiToken = null;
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
            throw new DecisionTransportException("Cloudflare credentials are not configured");
        }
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
            throw new DecisionTransportException("Cloudflare answered HTTP " + e.getStatusCode().value());
        } catch (RestClientException e) {
            throw new DecisionTransportException("Cloudflare call failed: " + e.getClass().getSimpleName());
        }
        JsonNode result = response == null ? null : response.path("result");
        if (result == null || result.isMissingNode()) {
            throw new DecisionTransportException("Cloudflare answer without a result");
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
