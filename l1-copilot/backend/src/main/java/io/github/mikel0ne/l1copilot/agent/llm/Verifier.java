package io.github.mikel0ne.l1copilot.agent.llm;

public interface Verifier {

    Decision verify(String message, String intent, String focus, Stage stage);

    default Decision verify(String message, String intent, String focus) {
        return verify(message, intent, focus, Stage.NONE);
    }

    record Decision(String verdict, String reason) {
    }

    /** Where the conversation stood before this turn, taken from the graph state and never from the customer's text. */
    record Stage(String orderChoiceFor) {

        public static final Stage NONE = new Stage(null);

        public static Stage orderChoice(String intent) {
            return new Stage(intent);
        }
    }
}
