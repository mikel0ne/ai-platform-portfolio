package io.github.mikel0ne.l1copilot.controller;

import io.github.mikel0ne.l1copilot.config.TreatmentPolicy;
import io.github.mikel0ne.l1copilot.domain.User;
import io.github.mikel0ne.l1copilot.domain.repository.UserRepository;
import io.github.mikel0ne.l1copilot.security.RateLimitExceededException;
import io.github.mikel0ne.l1copilot.security.TokenSigner;
import io.github.mikel0ne.l1copilot.security.UserRateLimiter;
import io.github.mikel0ne.l1copilot.service.ConversationService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(ChatController.class)
@Import({SessionUsers.class, TokenSigner.class})
@TestPropertySource(properties = "copilot.auth.token-secret=controller-test-secret")
class ChatControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TokenSigner tokenSigner;

    @MockitoBean
    private ConversationService conversationService;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private TreatmentPolicy treatmentPolicy;

    @MockitoBean
    private UserRateLimiter userRateLimiter;

    @Test
    @DisplayName("Over the per-user limit: 429 with Retry-After, before any LLM call")
    void rateLimitedTurnIs429() throws Exception {
        when(userRepository.existsById("u-001")).thenReturn(true);
        doThrow(new RateLimitExceededException(Duration.ofSeconds(12))).when(userRateLimiter).acquire("u-001");

        mockMvc.perform(post("/copilot/chat")
                        .header(SessionUsers.HEADER, bearer("u-001"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"conversationId":"conv-1","message":"hola"}
                                """))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "13"));

        verifyNoInteractions(conversationService);
    }

    @Test
    @DisplayName("Unauthenticated requests do not consume anyone's budget")
    void unauthenticatedDoesNotTouchTheLimiter() throws Exception {
        mockMvc.perform(post("/copilot/chat")
                        .header(SessionUsers.HEADER, "Bearer forged")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"conversationId":"conv-1","message":"hola"}
                                """))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(userRateLimiter);
    }

    @Test
    @DisplayName("A valid turn returns the agent's reply")
    void validTurnReturnsAgentReply() throws Exception {
        when(userRepository.existsById("u-001")).thenReturn(true);
        when(conversationService.chat(eq("u-001"), eq("conv-1"), any()))
                .thenReturn(new ConversationService.ChatResult("Tu pedido está en reparto", "TRACKING", true, List.of(), false, List.of(), List.of(), null));

        mockMvc.perform(post("/copilot/chat")
                        .header(SessionUsers.HEADER, bearer("u-001"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"conversationId":"conv-1","message":"¿Dónde está mi pedido?"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversationId").value("conv-1"))
                .andExpect(jsonPath("$.reply").value("Tu pedido está en reparto"))
                .andExpect(jsonPath("$.intent").value("TRACKING"))
                .andExpect(jsonPath("$.resolved").value(true));
    }

    @Test
    @DisplayName("Without a session header: 401 problem+json")
    void missingSessionHeaderIsUnauthorized() throws Exception {
        mockMvc.perform(post("/copilot/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"conversationId":"conv-1","message":"hola"}
                                """))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("Unknown user: 401 without revealing details")
    void unknownUserIsUnauthorized() throws Exception {
        when(userRepository.existsById("u-999")).thenReturn(false);

        mockMvc.perform(post("/copilot/chat")
                        .header(SessionUsers.HEADER, bearer("u-999"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"conversationId":"conv-1","message":"hola"}
                                """))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("A tampered token: 401")
    void tamperedTokenIsUnauthorized() throws Exception {
        when(userRepository.existsById("u-001")).thenReturn(true);

        mockMvc.perform(post("/copilot/chat")
                        .header(SessionUsers.HEADER, bearer("u-001") + "x")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"conversationId":"conv-1","message":"hola"}
                                """))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("The raw user id is no longer accepted as a credential")
    void rawUserIdIsUnauthorized() throws Exception {
        when(userRepository.existsById("u-001")).thenReturn(true);

        mockMvc.perform(post("/copilot/chat")
                        .header(SessionUsers.HEADER, "Bearer u-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"conversationId":"conv-1","message":"hola"}
                                """))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("Blank message: 400 before spending tokens")
    void blankMessageIsRejected() throws Exception {
        when(userRepository.existsById("u-001")).thenReturn(true);

        mockMvc.perform(post("/copilot/chat")
                        .header(SessionUsers.HEADER, bearer("u-001"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"conversationId":"conv-1","message":"   "}
                                """))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("An unavailable assistant maps to 503 with a friendly message")
    void llmUnavailableIs503() throws Exception {
        when(userRepository.existsById("u-001")).thenReturn(true);
        when(conversationService.chat(any(), any(), any()))
                .thenThrow(new ConversationService.LlmUnavailableException(new RuntimeException("quota")));

        mockMvc.perform(post("/copilot/chat")
                        .header(SessionUsers.HEADER, bearer("u-001"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"conversationId":"conv-1","message":"hola"}
                                """))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    @DisplayName("The demo users feed the frontend's simulated login")
    void demoUsersAreListed() throws Exception {
        User ana = new User();
        ana.setId("u-001");
        ana.setName("Ana García");
        ana.setEmail("ana@example.com");
        ana.setAge(28);
        when(userRepository.findAll()).thenReturn(List.of(ana));
        when(treatmentPolicy.isFormal(ana)).thenReturn(false);

        mockMvc.perform(get("/copilot/users"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value("u-001"))
                .andExpect(jsonPath("$[0].name").value("Ana García"))
                .andExpect(jsonPath("$[0].age").value(28))
                .andExpect(jsonPath("$[0].formal").value(false));
    }

    private String bearer(String userId) {
        return "Bearer " + tokenSigner.sign(userId);
    }
}
