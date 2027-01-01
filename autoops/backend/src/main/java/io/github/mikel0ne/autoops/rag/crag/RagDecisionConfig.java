package io.github.mikel0ne.autoops.rag.crag;

import io.github.mikel0ne.autoops.config.LlmProperties;
import io.github.mikel0ne.autoops.config.PromptLoader;
import io.github.mikel0ne.autoops.llm.decision.DecisionModel;
import io.github.mikel0ne.autoops.llm.decision.TracedDecisionModel;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTracing;
import io.github.mikel0ne.autoops.rag.parts.QuestionPartsProperties;
import io.github.mikel0ne.autoops.rag.parts.QuestionSplitter;
import io.github.mikel0ne.autoops.rag.parts.SplitModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class RagDecisionConfig {

    @Bean
    DecisionModel graderDecisions(LlmProperties llm, GraderProperties properties, LangfuseTracing tracing) {
        return TracedDecisionModel.of(llm, properties.decisionModel(), properties.timeout(), tracing);
    }

    @Bean
    DecisionModel partsDecisions(LlmProperties llm, QuestionPartsProperties properties, LangfuseTracing tracing) {
        return TracedDecisionModel.of(llm, properties.decisionModel(), properties.timeout(), tracing);
    }

    @Bean
    DecisionGrader decisionGrader(@Qualifier("graderDecisions") DecisionModel decisions, GraderProperties properties) {
        return new DecisionGrader(decisions, properties);
    }

    // The chat model is resolved on use, so that its API key is not needed at startup.
    @Bean
    QuestionSplitter questionSplitter(@Qualifier("partsDecisions") DecisionModel decisions, ObjectProvider<SplitModel> splitModel,
                                      PromptLoader prompts, QuestionPartsProperties properties) {
        return new QuestionSplitter(decisions, () -> splitModel.getObject().chat(), prompts.load("rag_split.txt"), properties);
    }
}
