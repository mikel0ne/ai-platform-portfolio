package io.github.mikel0ne.autoops.rag.rerank;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.github.mikel0ne.autoops.rag.DocChunk;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Cross-encoder on Cloudflare Workers AI: ranks these Spanish documents better than the one next to Weaviate. */
public class CloudflareReranker implements Reranker {

    static final String URL = "https://api.cloudflare.com/client/v4/accounts/{account}/ai/run/";

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Answer(Result result) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Result(List<Score> response) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Score(int id, double score) {
    }

    private final RestClient client;
    private final RerankerProperties properties;

    public CloudflareReranker(RerankerProperties properties, RestClient.Builder builder) {
        this.properties = properties;
        this.client = builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + properties.apiToken().strip()).build();
    }

    @Override
    public List<DocChunk> rank(String question, List<DocChunk> chunks) {
        Answer answer = client.post().uri(URL + properties.model(), properties.accountId().strip())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("query", question, "contexts", chunks.stream().map(c -> Map.of("text", c.text())).toList()))
                .retrieve().body(Answer.class);
        List<Score> scores = answer == null || answer.result() == null ? null : answer.result().response();
        if (scores == null || scores.size() != chunks.size()) {
            throw new IllegalStateException("the reranker did not score every chunk");
        }
        return scores.stream().sorted(Comparator.comparingDouble(Score::score).reversed()).map(s -> chunks.get(s.id())).toList();
    }
}
