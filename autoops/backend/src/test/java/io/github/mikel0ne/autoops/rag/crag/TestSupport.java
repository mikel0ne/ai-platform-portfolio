package io.github.mikel0ne.autoops.rag.crag;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.github.mikel0ne.autoops.llm.decision.DecisionModel;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.Ranking;
import io.github.mikel0ne.autoops.rag.parts.QuestionSplitter;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

final class TestSupport {

    private TestSupport() {}

    static final class FakeRetriever implements DocRetriever {
        private final double[] scoresPerCall;
        int calls = 0;
        final List<Integer> receivedKs = new ArrayList<>();
        final List<String> receivedQueries = new ArrayList<>();

        FakeRetriever(double... scoresPerCall) {
            this.scoresPerCall = scoresPerCall;
        }

        @Override
        public synchronized List<DocChunk> candidates(String query, int k) {
            receivedKs.add(k);
            receivedQueries.add(query);
            double score = scoresPerCall[Math.min(calls, scoresPerCall.length - 1)];
            calls++;
            return List.of(new DocChunk("texto para: " + query, "Título", "fuente.md", "section", "", "test", score, "", 0, 0));
        }

        @Override
        public List<DocChunk> fullSection(String docId, String section) {
            return List.of();
        }

        @Override
        public List<DocChunk> neighboursInSection(String docId, String section, int order, int radius) {
            return List.of();
        }
    }

    static final class MultiChunkRetriever implements DocRetriever {
        private final List<List<DocChunk>> chunksPerCall;
        private final Map<String, List<DocChunk>> sections;
        int calls = 0;
        int sectionCalls = 0;
        int neighbourCalls = 0;
        final List<Integer> receivedKs = new ArrayList<>();

        MultiChunkRetriever(List<List<DocChunk>> chunksPerCall) {
            this(chunksPerCall, Map.of());
        }

        MultiChunkRetriever(List<List<DocChunk>> chunksPerCall, Map<String, List<DocChunk>> sections) {
            this.chunksPerCall = chunksPerCall;
            this.sections = sections;
        }

        @Override
        public synchronized List<DocChunk> candidates(String query, int k) {
            receivedKs.add(k);
            List<DocChunk> result = chunksPerCall.get(Math.min(calls, chunksPerCall.size() - 1));
            calls++;
            return result;
        }

        @Override
        public List<DocChunk> fullSection(String docId, String section) {
            sectionCalls++;
            return sections.getOrDefault(docId, List.of()).stream()
                    .filter(c -> c.section().equals(section))
                    .toList();
        }

        @Override
        public List<DocChunk> neighboursInSection(String docId, String section, int order, int radius) {
            neighbourCalls++;
            return sections.getOrDefault(docId, List.of()).stream()
                    .filter(c -> c.section().equals(section))
                    .filter(c -> Math.abs(c.order() - order) <= radius)
                    .toList();
        }
    }

    // Orders like the decision model, with a fixed score for each text; without scores, like any other reranker.
    static final class ScoringRetriever implements DocRetriever {
        private final Map<String, Double> scores;
        private final List<List<String>> found;
        final List<Integer> limits = new ArrayList<>();
        final List<String> asked = new ArrayList<>();
        boolean failAfterFirst;

        @SafeVarargs
        ScoringRetriever(Map<String, Double> scores, List<String>... found) {
            this.scores = scores;
            this.found = List.of(found);
        }

        @Override
        public List<DocChunk> candidates(String query, int limit) {
            if (failAfterFirst && !limits.isEmpty()) {
                throw new IllegalStateException("weaviate down");
            }
            List<String> texts = found.get(Math.min(limits.size(), found.size() - 1));
            limits.add(limit);
            return texts.stream().map(text -> new DocChunk(text, "T", "s.md", "S", "", "test", 0.5, "", 0, 0)).toList();
        }

        @Override
        public Ranking rank(String question, List<DocChunk> chunks, Map<String, Double> known, String scorer) {
            if (scores.isEmpty()) {
                return Ranking.unscored(chunks);
            }
            asked.add(question + " x" + chunks.stream().filter(c -> !known.containsKey(c.contentId())).count());
            return new Ranking(chunks.stream().sorted(Comparator.comparing((DocChunk c) -> scores.get(c.text())).reversed()).toList(),
                    chunks.stream().collect(Collectors.toMap(DocChunk::contentId, c -> scores.get(c.text()))), "scorer");
        }

        @Override
        public List<DocChunk> fullSection(String docId, String section) {
            return List.of();
        }

        @Override
        public List<DocChunk> neighboursInSection(String docId, String section, int order, int radius) {
            return List.of();
        }
    }

    static final class ScriptedChatModel implements ChatModel {
        private final Deque<String> gradeResponses;
        private final Deque<String> rewriteResponses;

        String translation = "";

        ScriptedChatModel(List<String> gradeResponses, List<String> rewriteResponses) {
            this.gradeResponses = new ArrayDeque<>(gradeResponses);
            this.rewriteResponses = new ArrayDeque<>(rewriteResponses);
        }

        @Override
        public ChatResponse chat(ChatRequest request) {
            String prompt = UserMessage.findLast(request.messages())
                    .map(UserMessage::singleText)
                    .orElse("");
            String next;
            if (prompt.startsWith("Translate")) {
                next = translation;
            } else if (prompt.contains("Veredictos")) {
                next = gradeResponses.isEmpty() ? grades("INSUFFICIENT") : gradeResponses.poll();
            } else {
                next = rewriteResponses.isEmpty() ? "consulta reformulada" : rewriteResponses.poll();
            }
            return ChatResponse.builder().aiMessage(AiMessage.from(next)).build();
        }
    }

    // ScriptedChatModel overrides chat(ChatRequest) entirely so it never fires listeners; this one delegates
    // through doChat and lets the default chat(ChatRequest) of LangChain4j call them.
    record ListeningChatModel(ChatModel delegate, ChatModelListener listener) implements ChatModel {

        @Override
        public List<ChatModelListener> listeners() {
            return List.of(listener);
        }

        @Override
        public ModelProvider provider() {
            return ModelProvider.GOOGLE_AI_GEMINI;
        }

        @Override
        public ChatResponse doChat(ChatRequest request) {
            return delegate.chat(request);
        }
    }

    static String grades(String... chunkVerdicts) {
        return grades(List.of(chunkVerdicts), List.of());
    }

    static String grades(List<String> chunkVerdicts, List<String> partCoverage) {
        return "{\"chunks\":[" + indexed(chunkVerdicts, "verdict") + "],\"parts\":["
                + parts(partCoverage) + "]}";
    }

    private static String parts(List<String> coverage) {
        return IntStream.range(0, coverage.size())
                .mapToObj(i -> "{\"part\":\"parte " + (i + 1) + "\",\"coverage\":\"" + coverage.get(i) + "\"}")
                .collect(Collectors.joining(","));
    }

    private static String indexed(List<String> values, String field) {
        return IntStream.range(0, values.size())
                .mapToObj(i -> "{\"index\":" + (i + 1) + ",\"" + field + "\":\"" + values.get(i) + "\"}")
                .collect(Collectors.joining(","));
    }

    // Without a decision model the chat model grades and the question is never split: what most of these tests script.
    static final DecisionGrader CHAT_MODEL_GRADES = new DecisionGrader(DecisionModel.NONE, null);

    static QuestionSplitter whole() {
        return splitting(Map.of());
    }

    static QuestionSplitter splitting(Map<String, List<String>> parts) {
        return new QuestionSplitter(DecisionModel.NONE, null, "", null) {
            @Override
            public List<String> parts(String question) {
                return parts.getOrDefault(question, List.of(question));
            }
        };
    }

    static ObjectProvider<TranslationModel> translator(ChatModel chat) {
        return provider(new TranslationModel(chat));
    }

    static <T> ObjectProvider<T> provider(T value) {
        return new ObjectProvider<>() {
            @Override
            public T getObject(Object... args) {
                return value;
            }

            @Override
            public T getObject() {
                return value;
            }

            @Override
            public T getIfAvailable() {
                return value;
            }

            @Override
            public T getIfUnique() {
                return value;
            }
        };
    }
}
