package io.github.mikel0ne.autoops.rag.crag;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import io.github.mikel0ne.autoops.config.PromptLoader;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseAttributes;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTracing;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.crag.llm.Grader;
import io.github.mikel0ne.autoops.rag.crag.nodes.ExpandNode;
import io.github.mikel0ne.autoops.rag.crag.nodes.GradeNode;
import io.github.mikel0ne.autoops.rag.crag.nodes.RetrieveNode;
import io.github.mikel0ne.autoops.rag.crag.nodes.RewriteNode;
import io.github.mikel0ne.autoops.rag.crag.nodes.SearchPartsNode;
import io.github.mikel0ne.autoops.rag.crag.nodes.TopKNode;
import io.github.mikel0ne.autoops.rag.crag.nodes.TranslateNode;
import io.github.mikel0ne.platform.commons.json.ControlCharTolerantChatModel;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import lombok.RequiredArgsConstructor;
import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.GraphStateException;
import org.bsc.langgraph4j.StateGraph;
import org.bsc.langgraph4j.hook.NodeHook;
import org.bsc.langgraph4j.utils.EdgeMappings;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import static org.bsc.langgraph4j.GraphDefinition.END;
import static org.bsc.langgraph4j.GraphDefinition.START;
import static org.bsc.langgraph4j.action.AsyncEdgeAction.edge_async;
import static org.bsc.langgraph4j.action.AsyncNodeAction.node_async;

@Component
@RequiredArgsConstructor
public class CragGraph {

    private final DocRetriever retriever;
    private final ObjectProvider<ChatModel> chatModel;
    private final ObjectProvider<TranslationModel> translationModel;
    private final CragProperties props;
    private final PromptLoader prompts;
    private final LangfuseTracing tracing;

    // Compiled lazily so the ChatModel (and its API key) is not needed at startup.
    private volatile CompiledGraph<CragState> compiled;

    public CompiledGraph<CragState> get() {
        CompiledGraph<CragState> local = compiled;
        if (local == null) {
            synchronized (this) {
                local = compiled;
                if (local == null) {
                    compiled = local = build();
                }
            }
        }
        return local;
    }

    private CompiledGraph<CragState> build() {
        ChatModel llm = chatModel.getObject();
        ChatModel tolerant = ControlCharTolerantChatModel.joining(llm);
        GradeNode grade = new GradeNode(AiServices.create(Grader.class, tolerant), props.maxIterations(), props.minDecisionScore());
        RewriteNode rewrite = new RewriteNode(
                llm, prompts.load("crag_rewrite.txt"), props.kStep(), props.kMax());
        TranslateNode translate = new TranslateNode(translationModel.getObject().chat(), prompts.load("rag_translate.txt"));
        // Two searches only pay off when a reranker orders what both found.
        String first = props.rerankCandidates() > 0 ? "translate" : "retrieve";
        try {
            return new StateGraph<>(CragState::new)
                    .addWrapCallNodeHook(nodeSpanHook(tracing))
                    .addNode("translate", node_async(translate))
                    .addNode("retrieve", node_async(new RetrieveNode(retriever, props)))
                    .addNode("topK", node_async(new TopKNode()))
                    .addNode("grade", node_async(grade))
                    .addNode("expand", node_async(new ExpandNode(retriever)))
                    .addNode("rewrite", node_async(rewrite))
                    .addNode("searchParts", node_async(new SearchPartsNode(retriever, props)))

                    .addEdge(START, first)
                    .addEdge("translate", "retrieve")
                    .addEdge("retrieve", "topK")
                    .addEdge("topK", "grade")

                    // The iteration cap lives on the edge, which guarantees termination whatever the grader says.
                    .addConditionalEdges("grade",
                            edge_async(s -> {
                                if (s.ungraded()) return "ok";
                                if (s.sufficient() && !s.lowScore(props.minDecisionScore())) return "ok";
                                if (s.iterations() >= props.maxIterations()) return "ok";
                                return SearchPartsNode.applies(s) ? "parts" : "retry";
                            }),
                            EdgeMappings.builder()
                                    .to("expand", "ok")
                                    .to("rewrite", "retry")
                                    .to("searchParts", "parts")
                                    .build())

                    .addEdge("expand", END)
                    .addEdge("rewrite", "retrieve")
                    .addEdge("searchParts", "topK")
                    .compile();
        } catch (GraphStateException e) {
            throw new IllegalStateException("Could not compile the CRAG graph", e);
        }
    }

    // A ThreadLocal scope is enough because node_async runs the node on the calling thread: that is what
    // hangs the ChatModelListener generation under the right node. Truly async nodes would break it.
    static NodeHook.WrapCall<CragState> nodeSpanHook(LangfuseTracing tracing) {
        return (nodeId, state, config, action) -> {
            Span span = tracing.child(nodeId, observationType(nodeId));
            try (Scope ignored = span.makeCurrent()) {
                return action.apply(state, config).whenComplete((delta, error) -> {
                    if (error != null) {
                        tracing.fail(span, error);
                    } else {
                        tracing.output(span, String.valueOf(delta));
                    }
                    span.end();
                });
            }
        };
    }

    private static String observationType(String nodeId) {
        return switch (nodeId) {
            case "translate", "grade", "rewrite" -> LangfuseAttributes.TYPE_CHAIN;
            case "retrieve", "searchParts" -> LangfuseAttributes.TYPE_RETRIEVER;
            default -> LangfuseAttributes.TYPE_SPAN;
        };
    }
}
