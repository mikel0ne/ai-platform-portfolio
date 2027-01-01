package io.github.mikel0ne.autoops.rag.crag;

import io.github.mikel0ne.autoops.llm.decision.DecisionModel;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.crag.llm.GradeResult;
import io.github.mikel0ne.autoops.rag.crag.llm.GradeResult.ChunkGrade;
import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/** Asks a decision model whether the chunks answer the question, and settles the doubtful cases with the score of the reranker. */
@RequiredArgsConstructor
public class DecisionGrader {

    /** Confident means there is no need to search again; an answer that is not stays as an answer when no round is left. */
    public record Grading(GradeResult result, boolean confident) {
    }

    private final DecisionModel model;
    private final GraderProperties properties;

    public boolean available() {
        return model.available();
    }

    /** The scores are P(yes) of the reranker by chunk id, and the best one is that of this round: NaN when another reranker gave the order. */
    public Grading grade(String question, List<DocChunk> chunks, String context, Map<String, Double> scores, double best) {
        double answer = model.decide("decision-grader", "PREGUNTA:\n" + question + "\n\nFRAGMENTOS:\n" + context + "\n",
                Map.of("answer", question(question))).probability("answer", "ANSWER");
        boolean answered = answer > properties.minAnswer();
        double weight = Double.isNaN(best) ? 0 : properties.scoreWeight();
        double confidence = (1 - weight) * answer + (weight == 0 ? 0 : weight * best);

        List<Integer> useful = IntStream.range(0, chunks.size())
                .filter(i -> !(scores.getOrDefault(chunks.get(i).contentId(), 1.0) < properties.minChunkScore())).boxed().toList();
        // The low scores alone reject nothing: without one useful chunk, an answer the model sees keeps them all.
        boolean all = useful.isEmpty() && answered;
        ChunkVerdict kept = answered ? ChunkVerdict.SUFFICIENT : ChunkVerdict.AMBIGUOUS;
        List<ChunkGrade> grades = IntStream.range(0, chunks.size())
                .mapToObj(i -> new ChunkGrade(i + 1, all || useful.contains(i) ? kept : ChunkVerdict.INSUFFICIENT)).toList();
        return new Grading(new GradeResult(grades, List.of()), confidence > properties.minConfidence());
    }

    // The wording is the measured one: changing it voids the numbers of ADR-020.
    private static Map<String, Object> question(String question) {
        return DecisionModel.choice("¿Qué dicen los FRAGMENTOS sobre esto: «" + question + "»? La pregunta puede venir con erratas, abreviada o "
                        + "llamar a las cosas de otra manera: entiéndela por su sentido más razonable.",
                "ANSWER", "lo contestan: dicen lo que se quiere saber, del todo o en lo principal",
                "OTHER", "hablan del mismo tema, pero de otra cosa o de otro aspecto: lo que se quiere saber no está",
                "NOTHING", "no tienen que ver");
    }
}
