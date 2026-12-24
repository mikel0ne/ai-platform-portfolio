package io.github.mikel0ne.autoops.security;

import java.util.List;
import java.util.regex.Pattern;

// Best effort: finds credentials by their format or by the name next to them. An unnamed random string goes through.
public final class SecretRedactor {

    public static final String MASK = "[REDACTED]";

    private record Rule(Pattern pattern, String replacement) {
    }

    private static final String SECRET_NAME = "[\\w.-]*(?:password|passwd|pwd|passphrase|secret|credential|api[_-]?key"
            + "|access[_-]?key|private[_-]?key|authorization|cookie|token(?!s|izer|[_-]?count))[\\w.-]*";

    private static final List<Rule> RULES = List.of(
            rule("(?s)-----BEGIN [A-Z ]*PRIVATE KEY-----.*?(?:-----END [A-Z ]*PRIVATE KEY-----|\\z)", MASK),
            // One line of a key body: Loki returns each line of a PEM block as a separate entry.
            rule("(?m)^\\s*[A-Za-z0-9+/]{60,}={0,2}\\s*$", MASK),
            rule("\\beyJ[\\w-]+\\.[\\w-]+\\.[\\w-]*", MASK),
            rule("\\b(?:gh[pousr]_|github_pat_|glpat-|sk-|pk-lf-|xox[a-z]-|AIza|hf_|nvapi-)[\\w-]{16,}", MASK),
            rule("\\b(?:AKIA|ASIA)[A-Z0-9]{16}\\b", MASK),
            rule("(?i)\\b(bearer|basic)\\s+[\\w.~+/=-]{8,}", "$1 " + MASK),
            rule("(\\w+://[^\\s:/@]*):[^\\s/@]+@", "$1:" + MASK + "@"),
            rule("(?i)(" + SECRET_NAME + "\\\\*[\"']?\\s*[:=]\\s*)(\\\\*[\"'])(?:(?!\\2).)+\\2", "$1$2" + MASK + "$2"),
            rule("(?i)(" + SECRET_NAME + "\\\\*[\"']?\\s*[:=]\\s*)(?![\\\\\"'\\s\\[])[^\\s\"'\\\\]+(?: \\[REDACTED])?", "$1" + MASK));

    // Colour codes, invisible and direction-changing characters: what the reader cannot see, the model would still read.
    private static final Pattern HIDDEN = Pattern.compile("\\x1B\\[[0-9;?]*[ -/]*[@-~]|[\\p{Cf}\\p{Cc}&&[^\\n\\r\\t]]");

    private SecretRedactor() {
    }

    public static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String clean = HIDDEN.matcher(text).replaceAll("");
        for (Rule rule : RULES) {
            clean = rule.pattern().matcher(clean).replaceAll(rule.replacement());
        }
        return clean;
    }

    private static Rule rule(String regex, String replacement) {
        return new Rule(Pattern.compile(regex), replacement);
    }
}
