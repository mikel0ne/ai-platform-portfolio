package io.github.mikel0ne.l1copilot.config;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import io.github.mikel0ne.l1copilot.agent.BoundedMemorySaver;
import io.github.mikel0ne.l1copilot.agent.SupportAgentGraph;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.cloudflare.ClefTransport;
import io.github.mikel0ne.l1copilot.agent.llm.ActionRawVerifier;
import io.github.mikel0ne.l1copilot.agent.llm.ClefVerifier;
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
import io.github.mikel0ne.l1copilot.resilience.FallbackCircuitBreaker;
import io.github.mikel0ne.l1copilot.observability.LangfuseModelTracing;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.CompileConfig;
import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.GraphRepresentation;
import org.bsc.langgraph4j.GraphStateException;
import org.bsc.langgraph4j.checkpoint.BaseCheckpointSaver;
import org.springframework.beans.factory.annotation.Value;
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
        return AiServices.create(Responder.class, responseChatModel);
    }

    @Bean
    @ChattyResponder
    public Responder chattyResponder(@ChattyModel ChatModel chatChatModel) {
        return AiServices.create(Responder.class, chatChatModel);
    }

    @Bean
    public TicketWriter ticketWriter(@TicketModel ChatModel ticketChatModel) {
        return AiServices.create(TicketWriter.class, new ControlCharTolerantChatModel(ticketChatModel));
    }

    @Bean
    public Verifier verifier(@Deterministic ChatModel chatModel, VerifierProperties properties, ClefTransport clef,
                             CircuitBreakerProperties breaker, GeminiFallbackModels fallbackModels,
                             LangChain4jProperties gemini, LangfuseModelTracing tracing) {
        ChatModel fallbackModel = StringUtils.hasText(gemini.apiKey())
                ? fallbackModels.get(properties.fallback().model(), LangfuseModelTracing.VERIFIER)
                : chatModel;
        return verifierFor(properties, chatModel, fallbackModel, tracing.traced(clef, LangfuseModelTracing.VERIFIER), breaker);
    }

    static Verifier verifierFor(VerifierProperties properties, ChatModel chatModel, ClefTransport clef,
                                CircuitBreakerProperties breakerProperties) {
        return verifierFor(properties, chatModel, chatModel, clef, breakerProperties);
    }

    // Without Cloudflare credentials a Clef verifier could not answer a single turn, so it falls back to Gemini.
    static Verifier verifierFor(VerifierProperties properties, ChatModel chatModel, ChatModel fallbackModel,
                                ClefTransport clef, CircuitBreakerProperties breakerProperties) {
        Verifier gemini = geminiVerifier(chatModel);
        if (!properties.backend().isClef()) {
            return gemini;
        }
        if (!clef.isConfigured()) {
            log.warn("Verifier backend {} needs CLOUDFLARE_ACCOUNT_ID / CLOUDFLARE_API_TOKEN: using Gemini instead",
                    properties.backend().model());
            return gemini;
        }
        log.info("Verifier on {} (Cloudflare Workers AI), SURE below {} counts as DOUBT, Gemini fallback {}",
                properties.backend().model(), properties.sureThreshold(),
                properties.fallback().enabled() ? "on (" + properties.fallback().model() + ")" : "off");
        String model = properties.backend().model();
        Verifier clefRead = new ClefVerifier(clef, model, "/prompts/read_verifier.txt", properties.sureThreshold());
        Verifier clefAction = new ClefVerifier(clef, model, "/prompts/action_verifier.txt", properties.sureThreshold());
        if (!properties.fallback().enabled()) {
            return new RoutingVerifier(clefRead, clefAction);
        }
        FallbackCircuitBreaker breaker = new FallbackCircuitBreaker("verifier", breakerProperties);
        Verifier fallback = geminiVerifier(fallbackModel);
        return new RoutingVerifier(new FallbackVerifier(clefRead, fallback, breaker),
                new FallbackVerifier(clefAction, fallback, breaker));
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
