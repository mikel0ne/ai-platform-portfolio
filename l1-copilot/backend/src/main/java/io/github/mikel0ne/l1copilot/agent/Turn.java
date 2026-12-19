package io.github.mikel0ne.l1copilot.agent;

import java.io.Serializable;

public record Turn(Role role, String text) implements Serializable {

    public static final String BLOCKED_TEXT = "[mensaje bloqueado]";

    public enum Role {
        USER, AGENT,
        // Never stored: an order to the history reducer that only code creates, never from the customer's text.
        RETRACT_LAST_USER
    }

    public Turn {
        if (role == null) {
            throw new IllegalArgumentException("a turn needs a role");
        }
        text = text == null ? "" : text;
    }

    public static Turn user(String text) {
        return new Turn(Role.USER, text);
    }

    public static Turn agent(String text) {
        return new Turn(Role.AGENT, text);
    }

    public static Turn retractLastUser() {
        return new Turn(Role.RETRACT_LAST_USER, "");
    }
}
