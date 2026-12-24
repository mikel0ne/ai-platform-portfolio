package io.github.mikel0ne.autoops.chat;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;

/** Only for the sentences written by code: the prompt asks the model for the language of the question. */
enum QuestionLanguage {
    SPANISH, ENGLISH;

    private static final Set<String> ENGLISH_WORDS = Set.of("the", "is", "are", "how", "what", "which", "where", "when", "why", "who",
            "does", "do", "can", "should", "to", "of", "in", "and", "my", "i", "it", "for", "with", "this", "that");
    private static final Set<String> SPANISH_WORDS = Set.of("el", "la", "los", "las", "de", "del", "que", "qué", "cómo", "como", "cuál",
            "dónde", "cuándo", "es", "son", "se", "en", "un", "una", "y", "mi", "por", "para", "con", "al");

    static QuestionLanguage of(String question) {
        String[] words = question.toLowerCase(Locale.ROOT).split("[^\\p{L}]+");
        long english = count(words, ENGLISH_WORDS);
        // One word is not enough: people paste error messages and expect the answer in Spanish.
        return english > 1 && english > count(words, SPANISH_WORDS) ? ENGLISH : SPANISH;
    }

    private static long count(String[] words, Set<String> known) {
        return Arrays.stream(words).filter(known::contains).count();
    }
}
