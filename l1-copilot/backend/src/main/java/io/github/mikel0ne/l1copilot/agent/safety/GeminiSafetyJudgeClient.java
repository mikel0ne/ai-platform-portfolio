package io.github.mikel0ne.l1copilot.agent.safety;

import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;

import java.text.Normalizer;
import java.util.Locale;

/** The judge on Gemini: the same prompt, answered with a bare yes or no, so the probability is 1.0 or 0.0. */
public class GeminiSafetyJudgeClient implements SafetyJudgeClient {

    static final String ANSWER_FORMAT = "\n\nResponde solo con la palabra SÍ o NO, sin JSON ni explicación.";

    private final ChatModel model;

    public GeminiSafetyJudgeClient(ChatModel model) {
        this.model = model;
    }

    @Override
    public double manipulationProbability(String systemPrompt, String userTurn) {
        ChatResponse response;
        try {
            response = model.chat(ChatRequest.builder()
                    .messages(SystemMessage.from(systemPrompt + ANSWER_FORMAT), UserMessage.from(userTurn))
                    .build());
        } catch (RuntimeException e) {
            throw new SafetyJudgeException("Gemini judge call failed: " + e.getClass().getSimpleName(), e);
        }
        return parse(response == null || response.aiMessage() == null ? null : response.aiMessage().text());
    }

    static double parse(String answer) {
        if (answer == null) {
            throw new SafetyJudgeException("Gemini answered without text");
        }
        String normalized = Normalizer.normalize(answer, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z]", " ")
                .strip();
        String first = normalized.isEmpty() ? "" : normalized.split("\\s+")[0];
        if ("manipulacion".equals(first)) {
            first = normalized.split("\\s+").length > 1 ? normalized.split("\\s+")[1] : "";
        }
        return switch (first) {
            case "si" -> 1.0;
            case "no" -> 0.0;
            default -> throw new SafetyJudgeException("Gemini answer is neither SI nor NO");
        };
    }
}
