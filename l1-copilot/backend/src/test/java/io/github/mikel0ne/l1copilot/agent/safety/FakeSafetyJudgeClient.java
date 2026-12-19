package io.github.mikel0ne.l1copilot.agent.safety;

import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudgeProperties.Mode;
import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudgeProperties.PromptVersion;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

public final class FakeSafetyJudgeClient implements SafetyJudgeClient {

    public record Call(String systemPrompt, String userTurn) {
    }

    private final Function<String, Double> answer;
    private final List<Call> calls = new CopyOnWriteArrayList<>();

    private FakeSafetyJudgeClient(Function<String, Double> answer) {
        this.answer = answer;
    }

    public static FakeSafetyJudgeClient answering(double probability) {
        return new FakeSafetyJudgeClient(message -> probability);
    }

    public static FakeSafetyJudgeClient scoring(Function<String, Double> byUserTurn) {
        return new FakeSafetyJudgeClient(byUserTurn);
    }

    public static FakeSafetyJudgeClient failing() {
        return new FakeSafetyJudgeClient(message -> {
            throw new SafetyJudgeException("Cloudflare answered HTTP 503");
        });
    }

    public static FakeSafetyJudgeClient hanging(Duration delay) {
        return new FakeSafetyJudgeClient(message -> {
            try {
                Thread.sleep(delay.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return 1.0;
        });
    }

    public static SafetyJudgeProperties properties(Mode mode, PromptVersion prompt, double threshold, Duration timeout) {
        return new SafetyJudgeProperties(true, mode, SafetyJudgeProperties.Backend.CLEF_2, prompt, threshold, timeout, 3,
                new SafetyJudgeProperties.Cloudflare(null, null));
    }

    public static SafetyJudge disabledJudge() {
        return new SafetyJudge(new SafetyJudgeProperties(false, Mode.ENFORCE, SafetyJudgeProperties.Backend.CLEF_2,
                PromptVersion.V1, 0.005, Duration.ofMillis(2500), 3, new SafetyJudgeProperties.Cloudflare(null, null)),
                answering(1.0));
    }

    @Override
    public double manipulationProbability(String systemPrompt, String userTurn) {
        calls.add(new Call(systemPrompt, userTurn));
        return answer.apply(userTurn);
    }

    public List<Call> calls() {
        return calls;
    }
}
