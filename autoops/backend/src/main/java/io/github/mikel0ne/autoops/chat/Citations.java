package io.github.mikel0ne.autoops.chat;

import io.github.mikel0ne.autoops.rag.DocChunk;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Turns the fragment numbers the writer cites into the documents they belong to. The model only picks a number, so it cannot
 * misspell a title, copy the example of the prompt or name a document it never saw.
 */
final class Citations {

    private static final Pattern CODE = Pattern.compile("(?s)```.*?(?:```|\\z)|`[^`\\n]*`");
    private static final Pattern NUMBERS = Pattern.compile("[ \\t]*((?:\\[\\d{1,2}(?:\\s*,\\s*\\d{1,2})*][ \\t]*)+)");

    private Citations() {
    }

    static String resolve(String answer, List<DocChunk> chunks) {
        StringBuilder out = new StringBuilder();
        int from = 0;
        Matcher code = CODE.matcher(answer);
        while (code.find()) {
            out.append(resolveProse(answer.substring(from, code.start()), chunks)).append(code.group());
            from = code.end();
        }
        return out.append(resolveProse(answer.substring(from), chunks)).toString().strip();
    }

    private static String resolveProse(String text, List<DocChunk> chunks) {
        return NUMBERS.matcher(text).replaceAll(match -> Matcher.quoteReplacement(named(match, text, chunks)));
    }

    private static String named(MatchResult match, String text, List<DocChunk> chunks) {
        Set<String> documents = Arrays.stream(match.group(1).split("\\D+")).filter(number -> !number.isEmpty()).map(Integer::parseInt)
                .filter(number -> number >= 1 && number <= chunks.size()).map(number -> link(chunks.get(number - 1)))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        boolean wordFollows = match.end() < text.length() && Character.isLetterOrDigit(text.charAt(match.end()));
        String after = wordFollows ? " " : "";
        String before = match.start() > 0 && text.charAt(match.start() - 1) == '\n' ? "" : " ";
        return documents.isEmpty() ? after : before + "(" + String.join(", ", documents) + ")" + after;
    }

    private static String link(DocChunk chunk) {
        boolean linked = chunk.url() != null && !chunk.url().isBlank();
        return linked ? "[" + chunk.source() + "](" + chunk.url() + ")" : chunk.source();
    }
}
