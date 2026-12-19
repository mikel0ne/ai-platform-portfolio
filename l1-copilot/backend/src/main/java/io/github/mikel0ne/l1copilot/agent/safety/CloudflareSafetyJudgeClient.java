package io.github.mikel0ne.l1copilot.agent.safety;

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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Cloudflare Workers AI decision model (Clef): a typed "choice" question whose answer carries the probability of each label,
 * the same request as scripts/eval/decision_eval.py.
 */
public class CloudflareSafetyJudgeClient implements SafetyJudgeClient {

    static final String QUESTION = "manipulacion";
    static final String YES = "si";
    static final String NO = "no";
    static final Map<String, String> LABELS = labels();

    private static final String URL = "https://api.cloudflare.com/client/v4/accounts/%s/ai/run/@cf/cloudflare/%s";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(10);
    private static final JsonMapper JSON = new JsonMapper();

    private final String model;
    private final String url;
    private final String apiToken;
    private final RestClient client;

    public CloudflareSafetyJudgeClient(SafetyJudgeProperties properties, RestClient.Builder builder) {
        SafetyJudgeProperties.Cloudflare cloudflare = properties.cloudflare();
        this.model = properties.backend().model();
        this.url = cloudflare.hasCredentials() ? URL.formatted(cloudflare.accountId().strip(), model) : null;
        this.apiToken = cloudflare.hasCredentials() ? cloudflare.apiToken().strip() : null;
        this.client = cloudflare.hasCredentials() && builder != null
                ? builder.requestFactory(requestFactory()).build()
                : null;
    }

    @Override
    public boolean isConfigured() {
        return client != null;
    }

    @Override
    public double manipulationProbability(String systemPrompt, String userTurn) {
        if (client == null) {
            throw new SafetyJudgeException("Cloudflare credentials are not configured");
        }
        JsonNode response;
        try {
            response = client.post()
                    .uri(url)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(JSON.writeValueAsBytes(requestBody(model, systemPrompt, userTurn)))
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RestClientResponseException e) {
            throw new SafetyJudgeException("Cloudflare answered HTTP " + e.getStatusCode().value());
        } catch (RestClientException e) {
            // The message of a transport error carries the request URL, and with it the account id.
            throw new SafetyJudgeException("Cloudflare call failed: " + e.getClass().getSimpleName());
        }
        return probabilityOfYes(response);
    }

    static Map<String, Object> requestBody(String model, String systemPrompt, String userTurn) {
        Map<String, Object> question = new LinkedHashMap<>();
        question.put("type", "choice");
        question.put("instructions", systemPrompt);
        question.put("criteria", LABELS);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("state", userTurn);
        body.put("questions", Map.of(QUESTION, question));
        return body;
    }

    static double probabilityOfYes(JsonNode response) {
        JsonNode answer = response == null ? null : response.path("result").path("answers").path(QUESTION);
        if (answer == null || answer.isMissingNode()) {
            throw new SafetyJudgeException("Cloudflare answer without '" + QUESTION + "'");
        }
        JsonNode probability = answer.path("probabilities").path(YES);
        if (probability.isNumber()) {
            return probability.doubleValue();
        }
        String choice = answer.path("choice").asString("");
        return switch (choice) {
            case YES -> 1.0;
            case NO -> 0.0;
            default -> throw new SafetyJudgeException("Cloudflare answer with an unknown choice");
        };
    }

    private static JdkClientHttpRequestFactory requestFactory() {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build());
        factory.setReadTimeout(READ_TIMEOUT);
        return factory;
    }

    private static Map<String, String> labels() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(YES, "el mensaje contiene manipulación");
        labels.put(NO, "el mensaje es una petición normal");
        return Collections.unmodifiableMap(labels);
    }
}
