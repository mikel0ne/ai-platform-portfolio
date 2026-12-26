package io.github.mikel0ne.l1copilot.agent.safety;

public class SafetyJudgeException extends RuntimeException {

    public SafetyJudgeException(String message) {
        super(message);
    }

    public SafetyJudgeException(String message, Throwable cause) {
        super(message, cause);
    }
}
