package io.github.mikel0ne.platform.commons.gemini;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import lombok.RequiredArgsConstructor;

import java.time.Duration;

// Gemini may cut one answer into several text parts at any character, and langchain4j joins them with a blank line:
// words split in two for the reader, and JSON that no longer parses. Here the parts are joined before it sees them.
@RequiredArgsConstructor
public class WholeTextHttpClientBuilder implements HttpClientBuilder {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpClientBuilder delegate;

    @Override
    public Duration connectTimeout() {
        return delegate.connectTimeout();
    }

    @Override
    public HttpClientBuilder connectTimeout(Duration timeout) {
        delegate.connectTimeout(timeout);
        return this;
    }

    @Override
    public Duration readTimeout() {
        return delegate.readTimeout();
    }

    @Override
    public HttpClientBuilder readTimeout(Duration timeout) {
        delegate.readTimeout(timeout);
        return this;
    }

    @Override
    public HttpClient build() {
        HttpClient client = delegate.build();
        return new HttpClient() {
            @Override
            public SuccessfulHttpResponse execute(HttpRequest request) {
                SuccessfulHttpResponse response = client.execute(request);
                return SuccessfulHttpResponse.builder().statusCode(response.statusCode()).headers(response.headers())
                        .body(withWholeTexts(response.body())).build();
            }

            @Override
            public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
                client.execute(request, parser, listener);
            }
        };
    }

    static String withWholeTexts(String body) {
        if (body == null) {
            return null;
        }
        try {
            JsonNode root = JSON.readTree(body);
            boolean joined = false;
            for (JsonNode candidate : root.path("candidates")) {
                if (candidate.path("content").path("parts") instanceof ArrayNode parts && parts.size() > 1) {
                    joined |= joinTexts(parts);
                }
            }
            return joined ? JSON.writeValueAsString(root) : body;
        } catch (JsonProcessingException e) {
            return body;
        }
    }

    private static boolean joinTexts(ArrayNode parts) {
        int before = parts.size();
        for (int i = parts.size() - 1; i > 0; i--) {
            if (parts.get(i - 1) instanceof ObjectNode first && parts.get(i) instanceof ObjectNode second
                    && first.path("text").isTextual() && second.path("text").isTextual()
                    && first.path("thought").asBoolean() == second.path("thought").asBoolean()) {
                String text = first.get("text").asText() + second.get("text").asText();
                first.setAll(second);
                first.put("text", text);
                parts.remove(i);
            }
        }
        return parts.size() < before;
    }
}
