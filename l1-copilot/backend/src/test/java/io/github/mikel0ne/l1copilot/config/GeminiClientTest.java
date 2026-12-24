package io.github.mikel0ne.l1copilot.config;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class GeminiClientTest {

    @Test
    @DisplayName("An answer Gemini cuts into several parts is read in one piece, without line breaks inside its words")
    void splitAnswersAreReadWhole() throws Exception {
        HttpServer gemini = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        gemini.createContext("/", exchange -> {
            byte[] answer = """
                    {"candidates": [{"content": {"parts": [{"text": "{\\"intent\\": \\"TRACK"}, {"text": "ING\\"}"}]}, "finishReason": "STOP"}],
                     "usageMetadata": {"promptTokenCount": 1, "candidatesTokenCount": 1, "totalTokenCount": 2}}"""
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        gemini.start();
        try {
            String text = GeminiClient.builder("test", "gemini-test")
                    .baseUrl("http://127.0.0.1:" + gemini.getAddress().getPort()).build().chat("hola");

            assertThat(text).isEqualTo("{\"intent\": \"TRACKING\"}");
        } finally {
            gemini.stop(0);
        }
    }
}
