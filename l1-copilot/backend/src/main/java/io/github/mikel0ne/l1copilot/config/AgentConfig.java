package io.github.mikel0ne.l1copilot.config;

import io.github.mikel0ne.l1copilot.resilience.FallbackUsage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import io.github.mikel0ne.l1copilot.agent.BoundedMemorySaver;
import io.github.mikel0ne.l1copilot.agent.SupportAgentGraph;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.cloudflare.DecisionTransport;
import io.github.mikel0ne.l1copilot.agent.llm.ActionRawVerifier;
import io.github.mikel0ne.l1copilot.agent.llm.DecisionVerifier;
import io.github.mikel0ne.platform.commons.json.ControlCharTolerantChatModel;
import io.github.mikel0ne.l1copilot.agent.llm.FallbackVerifier;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier;
import io.github.mikel0ne.l1copilot.agent.llm.ParsingVerifier;
import io.github.mikel0ne.l1copilot.agent.llm.ReadRawVerifier;
import io.github.mikel0ne.l1copilot.agent.llm.Responder;
import io.github.mikel0ne.l1copilot.agent.llm.RoutingVerifier;
import io.github.mikel0ne.l1copilot.agent.llm.TicketWriter;
import io.github.mikel0ne.l1copilot.agent.llm.VerifierProperties;
import io.github.mikel0ne.l1copilot.agent.router.GeminiIntentClassifier;
import io.github.mikel0ne.l1copilot.agent.router.IntentPromptAssembler;
import io.github.mikel0ne.l1copilot.agent.llm.Verifier;
import io.github.mikel0ne.l1copilot.config.qualifier.ChattyModel;
import io.github.mikel0ne.l1copilot.config.qualifier.ChattyResponder;
import io.github.mikel0ne.l1copilot.config.qualifier.Deterministic;
import io.github.mikel0ne.l1copilot.config.qualifier.ResponseModel;
import io.github.mikel0ne.l1copilot.config.qualifier.TicketModel;
import io.github.mikel0ne.l1copilot.resilience.CircuitBreakerProperties;
import io.github.mikel0ne.platform.commons.resilience.FallbackCircuitBreaker;
import io.github.mikel0ne.l1copilot.observability.LangfuseModelTracing;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.CompileConfig;
import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.GraphRepresentation;
import org.bsc.langgraph4j.GraphStateException;
import org.bsc.langgraph4j.checkpoint.BaseCheckpointSaver;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.util.StringUtils;

@Configuration
@Slf4j
public class AgentConfig {


    @Bean
    public IntentClassifier intentClassifier(@Deterministic ChatModel chatModel) {
        return new GeminiIntentClassifier(chatModel, new IntentPromptAssembler());
    }

    @Bean
    @Primary
    public Responder responder(@ResponseModel ChatModel responseChatModel) {
        return Responder.over(responseChatModel);
    }

    @Bean
    @ChattyResponder
    public Responder chattyResponder(@ChattyModel ChatModel chatChatModel) {
        return Responder.over(chatChatModel);
    }

    @Bean
    public TicketWriter ticketWriter(@TicketModel ChatModel ticketChatModel) {
        return AiServices.create(TicketWriter.class, new ControlCharTolerantChatModel(ticketChatModel));
    }

    @Bean
    public Verifier verifier(@Deterministic ChatModel chatModel, VerifierProperties properties, DecisionTransport clef,
                             CircuitBreakerProperties breaker, GeminiFallbackModels fallbackModels,
                             LangChain4jProperties gemini, LangfuseModelTracing tracing,
                             @Qualifier("geminiDecisionTransport") DecisionTransport decisions) {
        ChatModel fallbackModel = StringUtils.hasText(gemini.apiKey())
                ? fallbackModels.get(properties.fallback().model(), LangfuseModelTracing.VERIFIER)
                : chatModel;
        return verifierFor(properties, chatModel, fallbackModel, tracing.traced(clef, LangfuseModelTracing.VERIFIER), breaker,
                tracing.traced(decisions, LangfuseModelTracing.VERIFIER));
    }

    static Verifier verifierFor(VerifierProperties properties, ChatModel chatModel, DecisionTransport clef,
                                CircuitBreakerProperties breakerProperties) {
        return verifierFor(properties, chatModel, chatModel, clef, breakerProperties);
    }

    static Verifier verifierFor(VerifierProperties properties, ChatModel chatModel, ChatModel fallbackModel,
                                DecisionTransport clef, CircuitBreakerProperties breakerProperties) {
        return verifierFor(properties, chatModel, fallbackModel, clef, breakerProperties, null);
    }

    // Without its credentials a decision verifier could not answer a single turn, so the next backend takes its place.
    static Verifier verifierFor(VerifierProperties properties, ChatModel chatModel, ChatModel fallbackModel,
                                DecisionTransport clef, CircuitBreakerProperties breakerProperties,
                                DecisionTransport decisions) {
        Verifier gemini = geminiVerifier(chatModel);
        VerifierProperties.Backend backend = properties.backend();
        if (!backend.isDecisionModel()) {
            return gemini;
        }
        boolean primaryIsClef = backend == VerifierProperties.Backend.CLEF_2;
        DecisionTransport transport = primaryIsClef ? clef : decisions;
        if (transport == null || !transport.isConfigured()) {
            log.warn("Verifier backend {} has no credentials: using Gemini instead", backend.model());
            return gemini;
        }
        boolean clefSecond = !primaryIsClef && clef.isConfigured()
                && properties.fallback().backend() == VerifierProperties.FallbackBackend.CLEF_2;
        String secondName = clefSecond ? VerifierProperties.Backend.CLEF_2.model() : properties.fallback().model();
        log.info("Verifier on {}, SURE below {} counts as DOUBT, fallback {}", backend.model(), properties.sureThreshold(),
                properties.fallback().enabled() ? "on (" + secondName + ")" : "off");
        Verifier read = decisionVerifier(transport, backend, "read", properties);
        Verifier action = decisionVerifier(transport, backend, "action", properties);
        if (!properties.fallback().enabled()) {
            return new RoutingVerifier(read, action);
        }
        FallbackCircuitBreaker breaker = new FallbackCircuitBreaker("verifier", breakerProperties.failureThreshold(), breakerProperties.openDuration());
        Verifier other = geminiVerifier(fallbackModel);
        Verifier secondRead = clefSecond ? decisionVerifier(clef, VerifierProperties.Backend.CLEF_2, "read", properties) : other;
        Verifier secondAction = clefSecond ? decisionVerifier(clef, VerifierProperties.Backend.CLEF_2, "action", properties) : other;
        String usage = clefSecond ? FallbackUsage.CLEF_FALLBACK : FallbackUsage.GEMINI_FALLBACK;
        return new RoutingVerifier(new FallbackVerifier(read, secondRead, breaker, usage),
                new FallbackVerifier(action, secondAction, breaker, usage));
    }

    private static Verifier decisionVerifier(DecisionTransport transport, VerifierProperties.Backend backend, String kind,
                                             VerifierProperties properties) {
        return new DecisionVerifier(transport, backend.model(), "/prompts/" + kind + "_verifier.txt", properties.sureThreshold());
    }

    private static Verifier geminiVerifier(ChatModel model) {
        ReadRawVerifier read = AiServices.create(ReadRawVerifier.class, model);
        ActionRawVerifier action = AiServices.create(ActionRawVerifier.class, model);
        return new RoutingVerifier(new ParsingVerifier(read::verify), new ParsingVerifier(action::verify));
    }

    @Bean
    public BaseCheckpointSaver checkpointSaver(
            @Value("${copilot.checkpoints.max-conversations:1000}") int maxConversations,
            @Value("${copilot.checkpoints.max-per-conversation:10}") int maxPerConversation) {
        return new BoundedMemorySaver(maxConversations, maxPerConversation);
    }

    @Bean
    public CompiledGraph<SupportState> supportAgent(SupportAgentGraph builder,
                                                    BaseCheckpointSaver checkpointSaver)
            throws GraphStateException {
        CompiledGraph<SupportState> graph = builder.build().compile(
                CompileConfig.builder()
                        .checkpointSaver(checkpointSaver)
                        .build());

        if (log.isDebugEnabled()) {
            log.debug("Agent topology (Mermaid):\n{}",
                    graph.getGraph(GraphRepresentation.Type.MERMAID, "L1 Support Copilot").content());
        }
        return graph;
    }
}
