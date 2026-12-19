package io.github.mikel0ne.l1copilot.agent.llm;

public interface IntentClassifier {

    RouterDecision classify(String message, String currentIntent, String awaiting, String candidates,
                            String focusOrder, String history);

    /** Strips any copy of the untrusted-history delimiter so user text cannot close the fence early. */
    public static String fenceSafe(String history) {
        return history.replaceAll("(?i)</?\\s*historial_no_fiable[^>]*>", "");
    }

    record RouterDecision(String intent, Long orderId, String confirmation, String navigation,
                          boolean orderRelated) {
        public RouterDecision(String intent, Long orderId, String confirmation, String navigation) {
            this(intent, orderId, confirmation, navigation, false);
        }
    }
}
