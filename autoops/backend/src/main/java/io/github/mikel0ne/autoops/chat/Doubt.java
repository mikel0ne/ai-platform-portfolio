package io.github.mikel0ne.autoops.chat;

import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;

/** Why the judge lowered the confidence of a written answer. */
public enum Doubt {

    UNSUPPORTED, UNANSWERED;

    @JsonValue
    public String code() {
        return name().toLowerCase(Locale.ROOT);
    }
}
