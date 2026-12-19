package io.github.mikel0ne.l1copilot.config;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import io.github.mikel0ne.l1copilot.agent.BoundedMemorySaver;
import io.github.mikel0ne.l1copilot.agent.SupportAgentGraph;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.llm.ActionRawVerifier;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier;
import io.github.mikel0ne.l1copilot.agent.llm.ParsingVerifier;
import io.github.mikel0ne.l1copilot.agent.llm.ReadRawVerifier;
import io.github.mikel0ne.l1copilot.agent.llm.Responder;
import io.github.mikel0ne.l1copilot.agent.llm.RoutingVerifier;
import io.github.mikel0ne.l1copilot.agent.llm.TicketWriter;
import io.github.mikel0ne.l1copilot.agent.router.ClefIntentClassifier;
import io.github.mikel0ne.l1copilot.agent.router.CloudflareClefTransport;
import io.github.mikel0ne.l1copilot.agent.router.GeminiIntentClassifier;
import io.github.mikel0ne.l1copilot.agent.router.IntentPromptAssembler;
import io.github.mikel0ne.l1copilot.agent.router.RouterProperties;
import io.github.mikel0ne.l1copilot.agent.llm.Verifier;
import io.github.mikel0ne.l1copilot.config.qualifier.ChattyModel;
import io.github.mikel0ne.l1copilot.config.qualifier.ChattyResponder;
import io.github.mikel0ne.l1copilot.config.qualifier.Deterministic;
import io.github.mikel0ne.l1copilot.config.qualifier.ResponseModel;
import io.github.mikel0ne.l1copilot.config.qualifier.TicketModel;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.CompileConfig;
import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.GraphRepresentation;
import org.bsc.langgraph4j.GraphStateException;
import org.bsc.langgraph4j.checkpoint.BaseCheckpointSaver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.web.client.RestClient;

import java.util.function.Supplier;

@Configuration
@Slf4j
public class AgentConfig {


    @Bean
    public IntentClassifier intentClassifier(@Deterministic ChatModel chatModel, RouterProperties router,
                                             ObjectProvider<RestClient.Builder> restClient) {
        return routerFor(router, chatModel, restClient::getObject);
    }

    // Without Cloudflare credentials a Clef router could not answer a single turn, so it falls back to Gemini.
    static IntentClassifier routerFor(RouterProperties router, ChatModel chatModel,
                                      Supplier<RestClient.Builder> restClient) {
        if (router.backend().isClef()) {
            if (router.cloudflare().hasCredentials()) {
                log.info("Router on {} (Cloudflare Workers AI)", router.backend().model());
                return new ClefIntentClassifier(new CloudflareClefTransport(router.cloudflare(), restClient.get()),
                        router.backend().model());
            }
            log.warn("Router backend {} needs CLOUDFLARE_ACCOUNT_ID / CLOUDFLARE_API_TOKEN: using Gemini instead",
                    router.backend().model());
        }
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
        return AiServices.create(TicketWriter.class, ticketChatModel);
    }

    @Bean
    public Verifier verifier(@Deterministic ChatModel chatModel) {
        ReadRawVerifier read = AiServices.create(ReadRawVerifier.class, chatModel);
        ActionRawVerifier action = AiServices.create(ActionRawVerifier.class, chatModel);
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
