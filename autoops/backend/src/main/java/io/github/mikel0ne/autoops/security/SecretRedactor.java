package io.github.mikel0ne.autoops.security;

import java.util.List;
import java.util.regex.Pattern;

// Best effort: finds credentials by their format or by the name next to them. An unnamed random string goes through.
public final class SecretRedactor {

    public static final String MASK = "[REDACTED]";
    static final int MAX_LINE = 8_192;

    private record Rule(Pattern pattern, String replacement) {
    }

    // Hostile log lines reach these patterns: each quantifier is possessive, bounded or always ends in a match (linear time).
    private static final String SECRET_NAME = "(?:password|passwd|pwd|passphrase|secret|credential|api[_-]?key"
            + "|access[_-]?key|private[_-]?key|authorization|cookie|token(?!s|izer|[_-]?count))[\\w.-]{0,128}+";
    private static final String ASSIGNED = SECRET_NAME + "\\\\{0,8}+[\"']?+\\s{0,16}+[:=]\\s{0,16}+";

    private static final List<Rule> RULES = List.of(
            rule("(?s)-----BEGIN [A-Z ]{0,40}PRIVATE KEY-----.*?(?:-----END [A-Z ]{0,40}PRIVATE KEY-----|\\z)", MASK),
            // One line of a key body: Loki returns each line of a PEM block as a separate entry.
            rule("(?m)^[ \\t]*+[A-Za-z0-9+/]{60,}+={0,2}+[ \\t\\r]*+$", MASK),
            rule("\\beyJ[\\w-]{1,1024}+\\.[\\w-]++(?:\\.[\\w-]*+)?+", MASK),
            rule("\\b(?:gh[pousr]_|github_pat_|glpat-|sk-|pk-lf-|xox[a-z]-|AIza|hf_|nvapi-)[\\w-]{16,}+", MASK),
            rule("\\b(?:AKIA|ASIA)[A-Z0-9]{16}\\b", MASK),
            // These headers hold several values and schemes, so the whole line goes instead of guessing which part is the secret.
            rule("(?i)((?:authorization|cookie)[\\w.-]{0,128}+\\\\{0,8}+[\"']?+[ \\t]{0,16}+[:=][ \\t]{0,16}+)[^\\r\\n]++", "$1" + MASK),
            rule("(?i)\\b(bearer|basic)\\s{1,16}+[\\w.~+/=-]{8,}+", "$1 " + MASK),
            rule("(://[^\\s:/@]*+):[^\\s/@]++@", "$1:" + MASK + "@"),
            rule("(?i)(" + ASSIGNED + ")\\[(?!REDACTED])[^\\]\\r\\n]++]?+", "$1" + MASK),
            // A value whose closing quote never comes, as in a truncated line, is hidden up to the end of the line.
            rule("(?im)(" + ASSIGNED + ")(\\\\{0,8}+[\"'])(?!\\2).+?((?<!\\\\)\\2|$)", "$1$2" + MASK + "$3"),
            rule("(?i)(" + ASSIGNED + ")(?![\\\\\"'\\s\\[])[^\\s\"'\\\\]++(?: \\[REDACTED])?+", "$1" + MASK));

    // Colour codes, invisible and direction-changing characters: what the reader cannot see, the model would still read.
    private static final Pattern HIDDEN = Pattern.compile("\\x1B\\[[0-9;?]*+[ -/]*+[@-~]|[\\p{Cf}\\p{Cc}&&[^\\n\\r\\t]]");

    private static final Pattern LONG_LINE = Pattern.compile("(?m)^(.{" + MAX_LINE + "})(.++)");

    private SecretRedactor() {
    }

    public static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String clean = HIDDEN.matcher(text).replaceAll("");
        clean = LONG_LINE.matcher(clean).replaceAll(cut -> "$1[" + cut.group(2).length() + " characters cut]");
        for (Rule rule : RULES) {
            clean = rule.pattern().matcher(clean).replaceAll(rule.replacement());
        }
        return clean;
    }

    private static Rule rule(String regex, String replacement) {
        return new Rule(Pattern.compile(regex), replacement);
    }
}
