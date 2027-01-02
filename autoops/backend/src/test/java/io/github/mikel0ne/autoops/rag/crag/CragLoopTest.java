package io.github.mikel0ne.autoops.rag.crag;

import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.github.mikel0ne.autoops.config.PromptLoader;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTestTracing;
import io.github.mikel0ne.autoops.rag.Confidence;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.RagResult;
import io.github.mikel0ne.autoops.rag.RagService;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static io.github.mikel0ne.autoops.rag.crag.TestSupport.grades;
import static org.assertj.core.api.Assertions.assertThat;

class CragLoopTest {

    private static final CragProperties SCORED = new CragProperties(5, 2, 0.5, 3, 12, 10, 10, 25, 0.65);

    private final PromptLoader prompts = new PromptLoader();

    private RagService service(DocRetriever retriever, CragProperties props,
                                List<String> gradeResponses, List<String> rewriteResponses) {
        var chat = new TestSupport.ScriptedChatModel(gradeResponses, rewriteResponses);
        var graph = new CragGraph(retriever, TestSupport.provider(chat), TestSupport.translator(chat), TestSupport.CHAT_MODEL_GRADES, props, prompts, LangfuseTestTracing.noop());
        return new RagService(TestSupport.whole(), graph, props, LangfuseTestTracing.noop(), LangfuseTestTracing.noopScores());
    }

    @Test
    void converges_on_first_pass_without_rewriting() {
        var retriever = new TestSupport.FakeRetriever(0.9);
        var props = new CragProperties(5, 2, 0.5, 3, 12);

        RagResult result = service(retriever, props, List.of(grades("SUFFICIENT")), List.of())
                .search("probes", 5);

        assertThat(result.iterations()).isZero();
        assertThat(result.confidence()).isEqualTo(Confidence.HIGH);
        assertThat(result.chunks()).isNotEmpty();
        assertThat(retriever.calls).isEqualTo(1);
        assertThat(retriever.receivedKs).containsExactly(5);
    }

    @Test
    void reads_a_grading_whose_tokens_come_split_by_line_breaks() {
        String split = grades("SUFFICIENT").replace("SUFFICIENT", "SUFFIC\n\nIENT").replace("verdict", "\n\nverdict");

        RagResult result = service(new TestSupport.FakeRetriever(0.9), new CragProperties(5, 0, 0.5, 3, 12), List.of(split), List.of())
                .search("probes", 5);

        assertThat(result.confidence()).isEqualTo(Confidence.HIGH);
        assertThat(result.chunks()).isNotEmpty();
    }

    @Test
    void without_a_model_to_judge_them_the_documents_found_come_back_with_low_confidence() {
        ChatModel down = new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                throw new RateLimitException("quota exceeded");
            }
        };
        var props = new CragProperties(5, 2, 0.5, 3, 12);
        var graph = new CragGraph(new TestSupport.FakeRetriever(0.9), TestSupport.provider(down), TestSupport.translator(down), TestSupport.CHAT_MODEL_GRADES, props, prompts, LangfuseTestTracing.noop());

        RagResult result = new RagService(TestSupport.whole(), graph, props, LangfuseTestTracing.noop(), LangfuseTestTracing.noopScores()).search("probes", 5);

        assertThat(result.chunks()).isNotEmpty();
        assertThat(result.confidence()).isEqualTo(Confidence.LOW);
        assertThat(result.iterations()).isZero();
        assertThat(result.unjudged()).isTrue();
    }

    @Test
    void gradings_that_cannot_be_read_on_any_round_are_not_an_abstention() {
        RagResult result = service(new TestSupport.FakeRetriever(0.9), new CragProperties(5, 1, 0.5, 3, 12),
                List.of("not json", "not json"), List.of("reescrita")).search("probes", 5);

        assertThat(result.confidence()).isEqualTo(Confidence.LOW);
        assertThat(result.chunks()).isNotEmpty();
        assertThat(result.unjudged()).isTrue();
    }

    @Test
    void a_grading_cut_short_does_not_undo_the_one_before() {
        String half = """
                {"chunks":[{"index":1,"verdict":"SUFFICIENT"}],
                 "parts":[{"part":"a","coverage":"COVERED"},{"part":"b","coverage":"NOT_COVERED"}]}""";

        RagResult result = service(new TestSupport.FakeRetriever(0.9), new CragProperties(5, 1, 0.5, 3, 12),
                List.of(half, half.substring(0, 40)), List.of("reescrita")).search("a y b", 5);

        assertThat(result.iterations()).isEqualTo(1);
        assertThat(result.confidence()).isEqualTo(Confidence.MEDIUM);
        assertThat(result.chunks()).isNotEmpty();
        assertThat(result.unjudged()).isFalse();
    }

    @Test
    void caps_the_requested_k_at_k_max() {
        var retriever = new TestSupport.FakeRetriever(0.9);
        var props = new CragProperties(5, 2, 0.5, 3, 12);

        service(retriever, props, List.of(grades("SUFFICIENT")), List.of()).search("probes", 500);

        assertThat(retriever.receivedKs).containsExactly(12);
    }

    @Test
    void rewrites_once_and_improves() {
        var retriever = new TestSupport.FakeRetriever(0.2, 0.9);
        var props = new CragProperties(5, 2, 0.5, 3, 12);

        RagResult result = service(retriever, props,
                List.of(grades("INSUFFICIENT"), grades("SUFFICIENT", "INSUFFICIENT")), List.of("prbs reformulada"))
                .search("prbs", 5);

        assertThat(result.iterations()).isEqualTo(1);
        assertThat(result.confidence()).isEqualTo(Confidence.HIGH);
        assertThat(retriever.calls).isEqualTo(2);
        assertThat(retriever.receivedKs).containsExactly(5, 8);
    }

    @Test
    void always_terminates_and_keeps_nothing_when_all_is_insufficient() {
        var retriever = new TestSupport.FakeRetriever(0.2);
        var props = new CragProperties(5, 2, 0.5, 3, 12);

        RagResult result = service(retriever, props,
                List.of(grades("INSUFFICIENT"), grades("INSUFFICIENT", "INSUFFICIENT"),
                        grades("INSUFFICIENT", "INSUFFICIENT", "INSUFFICIENT")),
                List.of("reformulada 1", "reformulada 2"))
                .search("consulta rara", 5);

        assertThat(result.iterations()).isEqualTo(2);
        assertThat(result.confidence()).isEqualTo(Confidence.NONE);
        assertThat(result.chunks()).isEmpty();
        assertThat(result.discardedCandidates()).isNotEmpty();
        assertThat(retriever.calls).isEqualTo(3);
        assertThat(retriever.receivedKs).containsExactly(5, 8, 11);
    }

    @Test
    void an_uncovered_part_of_a_compound_question_gives_medium_confidence() {
        var n1 = new DocChunk("Responde a la original.", "Guía", "probes.md", "A", "", "test", 0.9, "", 0, 0);
        var n2 = new DocChunk("No responde a nada en concreto.", "Guía", "probes.md", "B", "", "test",
                0.5, "", 0, 0);
        var retriever = new TestSupport.MultiChunkRetriever(List.of(List.of(n1, n2)));
        var props = new CragProperties(5, 0, 0.5, 3, 12);
        var chat = new TestSupport.ScriptedChatModel(
                List.of(grades(List.of("SUFFICIENT", "INSUFFICIENT"), List.of("COVERED", "NOT_COVERED"))),
                List.of());
        var graph = new CragGraph(retriever, TestSupport.provider(chat), TestSupport.translator(chat), TestSupport.CHAT_MODEL_GRADES, props, prompts, LangfuseTestTracing.noop());

        RagResult result = new RagService(TestSupport.whole(), graph, props, LangfuseTestTracing.noop(), LangfuseTestTracing.noopScores()).search("pregunta compuesta", 0);

        assertThat(result.confidence()).isEqualTo(Confidence.MEDIUM);
        assertThat(result.chunks()).containsExactly(n1);
    }

    @Test
    void only_ambiguous_on_all_questions_gives_low_confidence() {
        var n1 = new DocChunk("Toca el tema pero no lo resuelve.", "Guía", "probes.md", "A", "", "test",
                0.9, "", 0, 0);
        var retriever = new TestSupport.MultiChunkRetriever(List.of(List.of(n1)));
        var props = new CragProperties(5, 0, 0.5, 3, 12);

        RagResult result = service(retriever, props,
                List.of(grades(List.of("AMBIGUOUS"), List.of("PARTIAL"))), List.of())
                .search("pregunta dudosa", 5);

        assertThat(result.confidence()).isEqualTo(Confidence.LOW);
        assertThat(result.chunks()).containsExactly(n1);
    }

    @Test
    void high_but_irrelevant_score_does_not_skip_llm_grading() {
        var retriever = new TestSupport.FakeRetriever(5.0, 5.0);
        var props = new CragProperties(5, 2, 0.5, 3, 12);

        RagResult result = service(retriever, props,
                List.of(grades("INSUFFICIENT"), grades("INSUFFICIENT", "SUFFICIENT")), List.of("reformulada"))
                .search("recursos minimos de un microservicio", 5);

        assertThat(result.iterations()).isEqualTo(1);
        assertThat(retriever.calls).isEqualTo(2);
        assertThat(result.confidence()).isEqualTo(Confidence.HIGH);
    }

    @Test
    void the_first_pass_searches_the_question_as_asked() {
        var retriever = new TestSupport.FakeRetriever(0.9);
        var props = new CragProperties(5, 2, 0.5, 3, 12);

        var chat = new TestSupport.ScriptedChatModel(List.of(grades("SUFFICIENT")), List.of());
        var graph = new CragGraph(retriever, TestSupport.provider(chat), TestSupport.translator(chat), TestSupport.CHAT_MODEL_GRADES, props, prompts, LangfuseTestTracing.noop());

        RagResult result = new RagService(TestSupport.whole(), graph, props, LangfuseTestTracing.noop(), LangfuseTestTracing.noopScores()).search("probes", 0);

        assertThat(retriever.calls).isEqualTo(1);
        assertThat(retriever.receivedQueries).containsExactly("probes");
        assertThat(result.confidence()).isEqualTo(Confidence.HIGH);
    }

    @Test
    void filters_out_irrelevant_chunks_from_the_batch() {
        var good1 = new DocChunk("Las probes de liveness se configuran con...", "Guía", "probes.md",
                "Liveness", "", "test", 0.9, "", 0, 0);
        var bad = new DocChunk("La política de vacaciones del equipo es...", "RRHH", "rrhh.md",
                "Vacaciones", "", "test", 0.8, "", 0, 0);
        var good2 = new DocChunk("El timeout recomendado para probes es 5s", "Guía", "probes.md",
                "Timeouts", "", "test", 0.7, "", 0, 0);
        var retriever = new TestSupport.MultiChunkRetriever(List.of(List.of(good1, bad, good2)));
        var props = new CragProperties(5, 2, 0.5, 3, 12);

        RagResult result = service(retriever, props,
                List.of(grades("SUFFICIENT", "INSUFFICIENT", "SUFFICIENT")), List.of())
                .search("configuracion de probes", 5);

        assertThat(result.chunks()).containsExactly(good1, good2);
        assertThat(result.confidence()).isEqualTo(Confidence.HIGH);
        assertThat(result.iterations()).isZero();
    }

    @Test
    void retry_keeps_a_good_chunk_from_the_first_iteration() {
        var good = new DocChunk("Las probes de liveness se configuran con...", "Guía", "probes.md",
                "Liveness", "", "test", 0.9, "", 0, 0);
        var bad1 = new DocChunk("La política de vacaciones del equipo es...", "RRHH", "rrhh.md",
                "Vacaciones", "", "test", 0.1, "", 0, 0);
        var fresh1 = new DocChunk("Otro fragmento sin relación con la consulta", "Otros", "otros.md",
                "Seccion X", "", "test", 0.5, "", 0, 0);
        var fresh2 = new DocChunk("Otro fragmento más sin relación", "Otros", "otros.md",
                "Seccion Y", "", "test", 0.4, "", 0, 0);
        var retriever = new TestSupport.MultiChunkRetriever(List.of(
                List.of(good, bad1),
                List.of(fresh1, fresh2)));
        var props = new CragProperties(5, 2, 0.5, 3, 12);

        RagResult result = service(retriever, props,
                List.of(
                        grades("INSUFFICIENT", "INSUFFICIENT"),
                        grades("SUFFICIENT", "INSUFFICIENT", "INSUFFICIENT", "INSUFFICIENT")),
                List.of("probes reformulada"))
                .search("configuracion de probes", 5);

        assertThat(result.iterations()).isEqualTo(1);
        assertThat(result.confidence()).isEqualTo(Confidence.HIGH);
        assertThat(result.chunks()).containsExactly(good);
    }

    @Test
    void case_b_merges_a_single_hit_in_a_small_section() {
        var shortChunk = new DocChunk("Ver tabla de timeouts.", "Guía", "probes.md", "Timeouts", "", "test",
                0.9, "doc-probes", 200, 0);
        var part1 = new DocChunk("Las probes de liveness y readiness necesitan...",
                "Guía", "probes.md", "Timeouts", "", "test", 0.0, "doc-probes", 200, 0);
        var part2 = new DocChunk("...tabla de timeouts recomendados por tipo de probe.",
                "Guía", "probes.md", "Timeouts", "", "test", 0.0, "doc-probes", 200, 1);
        var retriever = new TestSupport.MultiChunkRetriever(
                List.of(List.of(shortChunk)),
                Map.of("doc-probes", List.of(part1, part2)));
        var props = new CragProperties(5, 2, 0.5, 3, 12);

        RagResult result = service(retriever, props, List.of(grades("SUFFICIENT")), List.of())
                .search("timeouts de las probes", 5);

        assertThat(result.chunks()).hasSize(1);
        assertThat(result.chunks().get(0).text())
                .contains("Las probes de liveness", "tabla de timeouts recomendados");
        assertThat(result.chunks().get(0).score()).isEqualTo(0.9);
        assertThat(result.confidence()).isEqualTo(Confidence.HIGH);
    }

    @Test
    void case_a_merges_the_section_when_several_of_its_cores_are_relevant() {
        var n1 = new DocChunk("Núcleo uno de la sección.", "Guía", "probes.md", "Timeouts", "", "test",
                0.9, "doc-x", 5000, 0);
        var n2 = new DocChunk("Núcleo dos de la sección.", "Guía", "probes.md", "Timeouts", "", "test",
                0.6, "doc-x", 5000, 1);
        var f1 = new DocChunk("Núcleo uno de la sección.", "Guía", "probes.md", "Timeouts", "", "test",
                0.0, "doc-x", 5000, 0);
        var f2 = new DocChunk("Núcleo dos de la sección.", "Guía", "probes.md", "Timeouts", "", "test",
                0.0, "doc-x", 5000, 1);
        var f3 = new DocChunk("Núcleo tres, no recuperado.", "Guía", "probes.md", "Timeouts", "", "test",
                0.0, "doc-x", 5000, 2);
        var retriever = new TestSupport.MultiChunkRetriever(
                List.of(List.of(n1, n2)),
                Map.of("doc-x", List.of(f1, f2, f3)));
        var props = new CragProperties(5, 2, 0.5, 3, 12);

        RagResult result = service(retriever, props, List.of(grades("SUFFICIENT", "SUFFICIENT")), List.of())
                .search("timeouts", 5);

        assertThat(result.chunks()).hasSize(1);
        assertThat(result.chunks().get(0).text())
                .contains("Núcleo uno", "Núcleo dos", "Núcleo tres");
        assertThat(retriever.sectionCalls).isEqualTo(1);
    }

    @Test
    void a_single_hit_brings_its_whole_section_when_it_fits() {
        var hit = chunk("Núcleo del medio.", 0.9, 7900, 4);
        var far = chunk("Núcleo lejano.", 0.0, 7900, 9);
        var retriever = new TestSupport.MultiChunkRetriever(List.of(List.of(hit)), Map.of("doc-z", List.of(hit, far)));

        RagResult result = service(retriever, new CragProperties(5, 2, 0.5, 3, 12), List.of(grades("SUFFICIENT")), List.of())
                .search("timeouts", 5);

        assertThat(result.chunks()).extracting(DocChunk::text).containsExactly("Núcleo del medio.\n\nNúcleo lejano.");
        assertThat(retriever.neighbourCalls).isZero();
    }

    @Test
    void a_section_too_large_to_fit_gives_each_hit_with_its_neighbours_once_and_in_order() {
        var section = IntStream.range(0, 9).mapToObj(i -> chunk("Núcleo " + i + ".", 0.0, 12000, i)).toList();
        var retriever = new TestSupport.MultiChunkRetriever(
                List.of(List.of(chunk("Núcleo 5.", 0.9, 12000, 5), chunk("Núcleo 3.", 0.6, 12000, 3))), Map.of("doc-z", section));

        RagResult result = service(retriever, new CragProperties(5, 2, 0.5, 3, 12),
                List.of(grades("SUFFICIENT", "SUFFICIENT")), List.of()).search("timeouts", 5);

        assertThat(result.chunks()).extracting(DocChunk::text)
                .containsExactly("Núcleo 2.\n\nNúcleo 3.\n\nNúcleo 4.\n\nNúcleo 5.\n\nNúcleo 6.");
        assertThat(result.chunks().get(0).score()).isEqualTo(0.9);
        assertThat(retriever.sectionCalls).isZero();
    }

    @Test
    void a_retry_searches_both_lines_of_the_rewrite_and_orders_what_they_find_against_the_original_question() {
        var retriever = new TestSupport.ScoringRetriever(Map.of("a", .1, "es", .2, "en", .9),
                List.of("a"), List.of("es"), List.of("en"));

        RagResult result = service(retriever, new CragProperties(5, 1, 0.5, 3, 12, 10, 10, 25, 0.5),
                List.of(grades("INSUFFICIENT"), grades("SUFFICIENT", "SUFFICIENT", "SUFFICIENT")), List.of("en español\nin English"))
                .search("pregunta", 5);

        assertThat(retriever.limits).containsExactly(10, 20, 20);
        assertThat(retriever.asked).containsExactly("pregunta x1", "pregunta x2");
        assertThat(result.chunks()).extracting(DocChunk::text).containsExactly("en", "es", "a");
    }

    @Test
    void a_low_decision_score_searches_again_although_the_grader_is_satisfied_and_both_findings_stay() {
        var retriever = new TestSupport.ScoringRetriever(Map.of("dudoso", 0.2, "bueno", 0.9), List.of("dudoso"), List.of("bueno"));

        RagResult result = service(retriever, SCORED, List.of(grades("SUFFICIENT"), grades("SUFFICIENT", "INSUFFICIENT")), List.of("reescrita"))
                .search("q", 5);

        assertThat(result.iterations()).isEqualTo(1);
        assertThat(result.confidence()).isEqualTo(Confidence.HIGH);
        assertThat(result.chunks()).extracting(DocChunk::text).containsExactly("bueno", "dudoso");
        assertThat(retriever.limits).containsExactly(10, 20);
    }

    @Test
    void a_low_score_retry_that_finds_nothing_better_leaves_the_accepted_answer_as_it_was() {
        var retriever = new TestSupport.ScoringRetriever(Map.of("aceptado", 0.3, "otro", 0.1), List.of("aceptado"), List.of("otro"));

        RagResult result = service(retriever, SCORED, List.of(grades("SUFFICIENT"), grades("INSUFFICIENT", "INSUFFICIENT"),
                grades("INSUFFICIENT", "INSUFFICIENT")), List.of("r1", "r2")).search("q", 5);

        assertThat(result.iterations()).isEqualTo(2);
        assertThat(result.confidence()).isEqualTo(Confidence.HIGH);
        assertThat(result.chunks()).extracting(DocChunk::text).containsExactly("aceptado");
        assertThat(result.unjudged()).isFalse();
        assertThat(retriever.limits).containsExactly(10, 20, 25);
    }

    @Test
    void a_low_score_retry_with_unreadable_gradings_keeps_the_accepted_answer() {
        var retriever = new TestSupport.ScoringRetriever(Map.of("aceptado", 0.3, "otro", 0.1), List.of("aceptado"), List.of("otro"));

        RagResult result = service(retriever, SCORED, List.of(grades("SUFFICIENT"), "not json", "not json"), List.of("r1", "r2")).search("q", 5);

        assertThat(result.confidence()).isEqualTo(Confidence.HIGH);
        assertThat(result.chunks()).extracting(DocChunk::text).containsExactly("aceptado");
    }

    @Test
    void a_low_score_retry_whose_search_or_grader_fails_keeps_the_accepted_answer() {
        var retriever = new TestSupport.ScoringRetriever(Map.of("aceptado", 0.3), List.of("aceptado"));
        retriever.failAfterFirst = true;
        var scripted = new TestSupport.ScriptedChatModel(List.of(grades("SUFFICIENT")), List.of("r1"));
        ChatModel downAfterRewrite = new ChatModel() {
            private int calls;

            @Override
            public ChatResponse chat(ChatRequest request) {
                if (++calls > 2) {
                    throw new RateLimitException("quota exceeded");
                }
                return scripted.chat(request);
            }
        };
        var graph = new CragGraph(retriever, TestSupport.provider(downAfterRewrite), TestSupport.translator(downAfterRewrite), TestSupport.CHAT_MODEL_GRADES, SCORED, prompts, LangfuseTestTracing.noop());

        RagResult result = new RagService(TestSupport.whole(), graph, SCORED, LangfuseTestTracing.noop(), LangfuseTestTracing.noopScores()).search("q", 5);

        assertThat(result.iterations()).isEqualTo(1);
        assertThat(result.confidence()).isEqualTo(Confidence.HIGH);
        assertThat(result.chunks()).extracting(DocChunk::text).containsExactly("aceptado");
        assertThat(result.unjudged()).isFalse();
    }

    @Test
    void without_a_score_of_the_decision_model_only_the_grader_decides() {
        var retriever = new TestSupport.ScoringRetriever(Map.of(), List.of("a"), List.of("b"));

        RagResult result = service(retriever, SCORED, List.of(grades("SUFFICIENT")), List.of()).search("q", 5);

        assertThat(result.iterations()).isZero();
        assertThat(result.confidence()).isEqualTo(Confidence.HIGH);
    }

    @Test
    void a_score_at_the_threshold_does_not_search_again() {
        var retriever = new TestSupport.ScoringRetriever(Map.of("a", 0.65), List.of("a"), List.of("b"));

        assertThat(service(retriever, SCORED, List.of(grades("SUFFICIENT")), List.of()).search("q", 5).iterations()).isZero();
    }

    @Test
    void a_retry_orders_every_merged_chunk_and_scores_only_the_new_ones_against_the_original_question() {
        List<String> first = IntStream.range(0, 10).mapToObj(i -> "viejo" + i).toList();
        List<String> second = IntStream.range(0, 20).mapToObj(i -> i < 3 ? "viejo" + i : "nuevo" + i).toList();
        Map<String, Double> scores = new HashMap<>();
        first.forEach(text -> scores.put(text, 0.1));
        second.forEach(text -> scores.putIfAbsent(text, 0.2));
        scores.put("nuevo19", 0.9);
        var retriever = new TestSupport.ScoringRetriever(scores, first, second);

        RagResult result = service(retriever, SCORED, List.of(grades("INSUFFICIENT"), grades("SUFFICIENT")), List.of("reescrita")).search("q", 5);

        assertThat(result.chunks()).extracting(DocChunk::text).containsExactly("nuevo19");
        assertThat(retriever.asked).containsExactly("q x10", "q x17");
    }

    @Test
    void the_first_search_adds_the_question_in_english_and_orders_both_against_the_original_one() {
        var retriever = new TestSupport.ScoringRetriever(Map.of("es", .7, "both", .8, "en", .9),
                List.of("es", "both"), List.of("both", "en"));

        RagResult result = searchTranslated(retriever, "the question", List.of(grades("SUFFICIENT", "SUFFICIENT", "SUFFICIENT")));

        assertThat(retriever.limits).containsExactly(10, 10);
        assertThat(retriever.asked).containsExactly("la pregunta x3");
        assertThat(result.chunks()).extracting(DocChunk::text).containsExactly("en", "both", "es");
    }

    @Test
    void a_question_that_translates_to_itself_is_searched_once() {
        var retriever = new TestSupport.ScoringRetriever(Map.of("es", .9), List.of("es"));

        searchTranslated(retriever, "La pregunta", List.of(grades("SUFFICIENT")));

        assertThat(retriever.limits).containsExactly(10);
    }

    private RagResult searchParts(TestSupport.FakeRetriever retriever, List<String> gradeResponses, String... parts) {
        var chat = new TestSupport.ScriptedChatModel(gradeResponses, List.of("otras palabras"));
        var props = new CragProperties(8, 1, 0.5, 3, 12);
        var graph = new CragGraph(retriever, TestSupport.provider(chat), TestSupport.translator(chat), TestSupport.CHAT_MODEL_GRADES, props, prompts, LangfuseTestTracing.noop());
        return new RagService(TestSupport.splitting(Map.of("doble", List.of(parts))), graph, props, LangfuseTestTracing.noop(), LangfuseTestTracing.noopScores())
                .search("doble", 0);
    }

    @Test
    void each_part_has_its_own_search_and_grading_and_only_the_one_without_an_answer_is_searched_again() {
        var retriever = new TestSupport.FakeRetriever(0.9);

        RagResult result = searchParts(retriever, List.of(grades("SUFFICIENT"), grades("INSUFFICIENT"), grades("SUFFICIENT")), "a", "b");

        assertThat(retriever.receivedQueries).containsExactly("a", "b", "otras palabras");
        assertThat(retriever.receivedKs).containsExactly(5, 5, 8);
        assertThat(result.chunks()).extracting(DocChunk::text).contains("texto para: a");
        assertThat(result.iterations()).isEqualTo(1);
        assertThat(result.confidence()).isEqualTo(Confidence.HIGH);
        assertThat(result.parts()).containsExactly("a", "b");
    }

    @Test
    void a_part_that_is_never_found_leaves_the_other_with_medium_confidence() {
        RagResult result = searchParts(new TestSupport.FakeRetriever(0.9), List.of(grades("SUFFICIENT"), grades("INSUFFICIENT"), grades("INSUFFICIENT")), "a", "b");

        assertThat(result.chunks()).extracting(DocChunk::text).containsExactly("texto para: a");
        assertThat(result.confidence()).isEqualTo(Confidence.MEDIUM);
    }

    @Test
    void the_parts_take_turns_and_what_two_of_them_find_is_read_once() {
        var shared = new DocChunk("común", "T", "s.md", "S", "", "test", 0.9, "", 0, 0);
        var a = new DocChunk("solo a", "T", "s.md", "S", "", "test", 0.8, "", 0, 0);
        var b = new DocChunk("solo b", "T", "s.md", "S", "", "test", 0.7, "", 0, 0);
        var retriever = new TestSupport.MultiChunkRetriever(List.of(List.of(shared, a), List.of(b, shared)));
        var chat = new TestSupport.ScriptedChatModel(List.of(grades("SUFFICIENT", "SUFFICIENT"), grades("SUFFICIENT", "SUFFICIENT")), List.of());
        var props = new CragProperties(8, 1, 0.5, 3, 12);
        var graph = new CragGraph(retriever, TestSupport.provider(chat), TestSupport.translator(chat), TestSupport.CHAT_MODEL_GRADES, props, prompts, LangfuseTestTracing.noop());

        RagResult result = new RagService(TestSupport.splitting(Map.of("doble", List.of("a", "b"))), graph, props, LangfuseTestTracing.noop(),
                LangfuseTestTracing.noopScores()).search("doble", 0);

        assertThat(result.chunks()).containsExactly(shared, b, a);
    }

    private RagResult searchTranslated(DocRetriever retriever, String translation, List<String> gradeResponses) {
        var chat = new TestSupport.ScriptedChatModel(gradeResponses, List.of());
        chat.translation = translation;
        var graph = new CragGraph(retriever, TestSupport.provider(chat), TestSupport.translator(chat), TestSupport.CHAT_MODEL_GRADES, SCORED, prompts, LangfuseTestTracing.noop());
        return new RagService(TestSupport.whole(), graph, SCORED, LangfuseTestTracing.noop(), LangfuseTestTracing.noopScores()).search("la pregunta", 0);
    }

    private static DocChunk chunk(String text, double score, int sectionChars, int order) {
        return new DocChunk(text, "Guía", "probes.md", "Timeouts", "", "test", score, "doc-z", sectionChars, order);
    }
}
