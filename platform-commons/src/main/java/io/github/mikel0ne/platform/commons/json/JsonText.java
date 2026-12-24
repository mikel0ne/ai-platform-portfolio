package io.github.mikel0ne.platform.commons.json;

/** The JSON object inside a model answer, without the raw control characters models leave in its strings. */
public final class JsonText {

    private JsonText() {
    }

    public static boolean hasObject(String raw) {
        return raw != null && raw.indexOf('{') >= 0 && raw.lastIndexOf('}') > raw.indexOf('{');
    }

    /** Raw control characters inside a string become escapes, so the text keeps its line breaks. */
    public static String sanitize(String raw) {
        return clean(raw, false);
    }

    /** Raw control characters inside a string disappear: right for keys, enums and numbers, which never hold one. */
    public static String joined(String raw) {
        return clean(raw, true);
    }

    private static String clean(String raw, boolean drop) {
        if (raw == null) {
            throw new IllegalArgumentException("null response");
        }
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end < start) {
            throw new IllegalArgumentException("no JSON object");
        }
        StringBuilder out = new StringBuilder(end - start + 1);
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i <= end; i++) {
            char c = raw.charAt(i);
            if (inString && !escaped && c < 0x20) {
                if (drop) {
                    continue;
                }
                switch (c) {
                    case '\n' -> out.append("\\n");
                    case '\r' -> out.append("\\r");
                    case '\t' -> out.append("\\t");
                    default -> out.append(' ');
                }
                continue;
            }
            out.append(c);
            if (escaped) {
                escaped = false;
            } else if (c == '\\' && inString) {
                escaped = true;
            } else if (c == '"') {
                inString = !inString;
            }
        }
        return out.toString();
    }
}
