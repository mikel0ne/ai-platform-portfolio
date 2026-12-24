package io.github.mikel0ne.autoops.rag.rerank;

import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTracing;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.opentelemetry.api.trace.Span;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RerankerTest {

    private static final RerankerProperties PROPERTIES = new RerankerProperties(RerankerProperties.Provider.CLOUDFLARE, "acc", "tok",
            "@cf/baai/bge-reranker-base", Duration.ofSeconds(3));

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer cloudflare = MockRestServiceServer.bindTo(builder).build();

    @Test
    void cloudflare_scores_become_an_order() {
        cloudflare.expect(requestTo("https://api.cloudflare.com/client/v4/accounts/acc/ai/run/@cf/baai/bge-reranker-base"))
                .andExpect(method(HttpMethod.POST)).andExpect(header("Authorization", "Bearer tok"))
                .andExpect(jsonPath("$.query").value("puerto")).andExpect(jsonPath("$.contexts[1].text").value("b"))
                .andRespond(withSuccess("{\"result\":{\"response\":[{\"id\":1,\"score\":0.9},{\"id\":0,\"score\":0.1}]},\"success\":true}",
                        MediaType.APPLICATION_JSON));

        assertThat(texts(new CloudflareReranker(PROPERTIES, builder).rank("puerto", chunks("a", "b")))).containsExactly("b", "a");
    }

    @Test
    void a_partial_answer_is_not_an_order() {
        cloudflare.expect(method(HttpMethod.POST)).andRespond(withSuccess("{\"result\":{\"response\":[{\"id\":1,\"score\":0.9}]}}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> new CloudflareReranker(PROPERTIES, builder).rank("puerto", chunks("a", "b")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void the_reranker_votes_but_does_not_decide_alone() {
        // It ranks the last result of the search first and the first one second.
        DocRetriever voting = retriever((question, found) -> List.of(found.get(3), found.get(0), found.get(1), found.get(2)));

        assertThat(texts(voting.rerank("puerto", chunks("a", "b", "c", "d"), 2))).containsExactly("a", "d");
    }

    @Test
    void the_search_order_stands_without_a_reranker_or_when_it_fails() {
        cloudflare.expect(method(HttpMethod.POST)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));

        assertThat(texts(retriever(null).rerank("puerto", chunks("a", "b", "c"), 2))).containsExactly("a", "b");
        assertThat(texts(retriever(new CloudflareReranker(PROPERTIES, builder)).rerank("puerto", chunks("a", "b", "c"), 2))).containsExactly("a", "b");
    }

    private static DocRetriever retriever(Reranker reranker) {
        LangfuseTracing tracing = mock(LangfuseTracing.class);
        when(tracing.child(any(), any())).thenReturn(Span.getInvalid());
        return new RerankingRetriever(mock(DocRetriever.class), reranker, tracing);
    }

    private static List<DocChunk> chunks(String... texts) {
        List<DocChunk> chunks = new ArrayList<>();
        for (String text : texts) {
            chunks.add(new DocChunk(text, "T", "s.md", "S", null, "git", 0, "d", 10, chunks.size()));
        }
        return Collections.unmodifiableList(chunks);
    }

    private static List<String> texts(List<DocChunk> chunks) {
        return chunks.stream().map(DocChunk::text).toList();
    }
}
