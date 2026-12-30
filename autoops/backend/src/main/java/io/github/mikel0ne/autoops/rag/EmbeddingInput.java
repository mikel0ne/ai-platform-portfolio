package io.github.mikel0ne.autoops.rag;

// gemini-embedding-2 ignores the task type: it reads the task, and the title of a document, in the text itself.
public final class EmbeddingInput {

    private static final String TASK_IN_TEXT_MODEL = "gemini-embedding-2";

    private EmbeddingInput() {
    }

    public static boolean carriesTaskInText(String model) {
        return TASK_IN_TEXT_MODEL.equals(model);
    }

    public static String query(String model, String question) {
        return carriesTaskInText(model) ? "task: search result | query: " + question : question;
    }

    public static String document(String model, Chunk chunk, boolean contextual) {
        if (carriesTaskInText(model)) {
            String path = headingPath(chunk);
            return "title: " + (path.isBlank() ? "none" : path) + " | text: " + chunk.text();
        }
        return contextual ? contextual(chunk) : chunk.text();
    }

    public static String contextual(Chunk chunk) {
        return headingPath(chunk) + "\n" + chunk.text();
    }

    private static String headingPath(Chunk chunk) {
        String section = chunk.section() == null ? "" : chunk.section();
        String title = chunk.title() == null ? "" : chunk.title();
        if (section.startsWith(title)) {
            return section;
        }
        return section.isBlank() ? title : title + " > " + section;
    }
}
