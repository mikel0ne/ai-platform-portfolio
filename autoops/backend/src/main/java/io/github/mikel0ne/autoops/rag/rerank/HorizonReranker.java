package io.github.mikel0ne.autoops.rag.rerank;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.github.mikel0ne.autoops.rag.DocChunk;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/** Horizon small, the cross-encoder the cluster serves (infra/components/reranker). */
public class HorizonReranker implements Reranker {

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Answer(List<Double> scores) {
    }

    private final RestClient client;

    HorizonReranker(String url, RestClient.Builder builder) {
        this.client = builder.baseUrl(url).build();
    }

    @Override
    public List<DocChunk> rank(String question, List<DocChunk> chunks) {
        Answer answer = client.post().uri("/rerank").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("query", question, "documents", chunks.stream().map(HorizonReranker::passage).toList()))
                .retrieve().body(Answer.class);
        List<Double> scores = answer == null ? null : answer.scores();
        if (scores == null || scores.size() != chunks.size()) {
            throw new IllegalStateException("the reranker did not score every chunk");
        }
        return IntStream.range(0, chunks.size()).boxed().sorted(Comparator.comparing(scores::get, Comparator.reverseOrder())).map(chunks::get).toList();
    }

    /** With the title and the section it ranks better than with the text alone. */
    public static String passage(DocChunk chunk) {
        return chunk.title() + "\n" + chunk.section() + "\n" + chunk.text();
    }
}
