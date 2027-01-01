package io.github.mikel0ne.autoops.chat;

import io.github.mikel0ne.autoops.rag.DocChunk;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Turns the fragment numbers the writer cites into footnote numbers, one per cited source in order of appearance. The model
 * only picks a number, so it cannot misspell a title, copy the example of the prompt or name a document it never saw.
 */
final class Citations {

    private static final Pattern CODE = Pattern.compile("(?s)```.*?(?:```|\\z)|`[^`\\n]*`");
    private static final Pattern NUMBERS = Pattern.compile("[ \\t]*((?:\\[\\d{1,2}(?:\\s*,\\s*\\d{1,2})*][ \\t]*)+)");
    // What the writer opens with when no fragment answers anything of the question.
    private static final Pattern DECLINED = Pattern.compile("^\\W*?\\[0]");
    private static final String SUPERSCRIPTS = "⁰¹²³⁴⁵⁶⁷⁸⁹";

    private Citations() {
    }

    /** The sources go in the order of their footnote numbers. A declined answer has none. */
    record Resolved(String text, List<DocChunk> sources, boolean declined) {
    }

    static Resolved resolve(String answer, List<DocChunk> chunks) {
        boolean declined = DECLINED.matcher(answer).find();
        // Without a list of sources a footnote would point nowhere, so a declined answer keeps none.
        List<DocChunk> citable = declined ? List.of() : chunks;
        Map<String, DocChunk> cited = new LinkedHashMap<>();
        String text = outsideCode(answer, prose -> resolveProse(prose, citable, cited)).strip();
        return new Resolved(text, List.copyOf(cited.values()), declined);
    }

    /** What the writer states, without the numbers it cites. */
    static String withoutNumbers(String answer) {
        return outsideCode(answer, prose -> NUMBERS.matcher(prose).replaceAll("")).strip();
    }

    private static String outsideCode(String answer, UnaryOperator<String> change) {
        StringBuilder out = new StringBuilder();
        int from = 0;
        Matcher code = CODE.matcher(answer);
        while (code.find()) {
            out.append(change.apply(answer.substring(from, code.start()))).append(code.group());
            from = code.end();
        }
        return out.append(change.apply(answer.substring(from))).toString();
    }

    private static String resolveProse(String text, List<DocChunk> chunks, Map<String, DocChunk> cited) {
        return NUMBERS.matcher(text).replaceAll(match -> Matcher.quoteReplacement(footnotes(match, text, chunks, cited)));
    }

    private static String footnotes(MatchResult match, String text, List<DocChunk> chunks, Map<String, DocChunk> cited) {
        String notes = Arrays.stream(match.group(1).split("\\D+")).filter(number -> !number.isEmpty()).map(Integer::parseInt)
                .filter(number -> number >= 1 && number <= chunks.size())
                .map(number -> footnote(chunks.get(number - 1), cited))
                .distinct().sorted().map(number -> link(number, cited))
                .collect(Collectors.joining(" "));
        boolean wordFollows = match.end() < text.length() && Character.isLetterOrDigit(text.charAt(match.end()));
        String after = wordFollows ? " " : "";
        // "![" would turn the link into an image
        boolean afterBang = match.start() > 0 && text.charAt(match.start() - 1) == '!';
        return notes.isEmpty() ? after : (afterBang ? " " : "") + notes + after;
    }

    // The same key as the list of sources shown beside the answer, so both carry the same number.
    private static int footnote(DocChunk chunk, Map<String, DocChunk> cited) {
        String key = chunk.source() + " | " + chunk.section();
        cited.putIfAbsent(key, chunk);
        return List.copyOf(cited.keySet()).indexOf(key) + 1;
    }

    private static String link(int number, Map<String, DocChunk> cited) {
        String note = String.valueOf(number).chars().mapToObj(digit -> String.valueOf(SUPERSCRIPTS.charAt(digit - '0')))
                .collect(Collectors.joining());
        String url = List.copyOf(cited.values()).get(number - 1).url();
        return url == null || url.isBlank() ? note : "[" + note + "](" + url + ")";
    }
}
