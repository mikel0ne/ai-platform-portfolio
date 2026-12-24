package io.github.mikel0ne.l1copilot.agent;

public enum Awaiting {

    NOTHING,

    ORDER_CHOICE,

    CANCEL_CONFIRM,

    RETURN_CONFIRM,

    TICKET_INFO,

    TICKET_CONFIRM;

    // For the router, extra text over a drafted incident is still its description, so the measured TICKET_INFO prompt serves both.
    public Awaiting asSeenByRouter() {
        return this == TICKET_CONFIRM ? TICKET_INFO : this;
    }

    public boolean preparingTicket() {
        return this == TICKET_INFO || this == TICKET_CONFIRM;
    }

    public static Awaiting fromState(String raw) {
        return EnumParsing.parse(Awaiting.class, raw, NOTHING, NOTHING);
    }
}
