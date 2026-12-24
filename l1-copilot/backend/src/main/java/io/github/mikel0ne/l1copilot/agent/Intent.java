package io.github.mikel0ne.l1copilot.agent;

public enum Intent {
    TRACKING(Kind.ORDER_READ),
    CANCEL(Kind.ORDER_CHANGE),
    RETURN(Kind.ORDER_CHANGE),
    SUPPORT(Kind.INCIDENT),
    TICKETS(Kind.INFORMATION),
    FAQ(Kind.DIGRESSION),
    CHATTY(Kind.DIGRESSION),
    OTHER(Kind.INFORMATION),
    NONE(Kind.UNKNOWN);

    // A new intent does not compile until it is classified, so no routing rule can forget it.
    private enum Kind { ORDER_READ, ORDER_CHANGE, INCIDENT, INFORMATION, DIGRESSION, UNKNOWN }

    private final Kind kind;

    Intent(Kind kind) {
        this.kind = kind;
    }

    /** Has effects beyond the conversation: changes an order or reaches a human agent. */
    public boolean isAction() {
        return kind == Kind.ORDER_CHANGE || kind == Kind.INCIDENT;
    }

    /** Goes through the verify node; an incident is verified by its own node, over the described problem. */
    public boolean needsVerify() {
        return kind == Kind.ORDER_READ || kind == Kind.ORDER_CHANGE;
    }

    public boolean targetsOrder() {
        return needsVerify() || kind == Kind.INCIDENT;
    }

    /** Never acts on an order, so an orderId it carries must not become the focus the next turn inherits. */
    public boolean isInformational() {
        return kind == Kind.INFORMATION || kind == Kind.DIGRESSION;
    }

    public boolean isDigression() {
        return kind == Kind.DIGRESSION;
    }

    public static Intent fromLlm(String raw) {
        return EnumParsing.parse(Intent.class, raw, NONE, OTHER);
    }
}
