package com.devilmihir.vision;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Wake-word helpers. The primary phrase is "hey vision".
 * Vosk sometimes spells it slightly differently ("hey visual", "hey wishing"),
 * and it may drop the "hey" — we accept those variants, but the speaker check
 * still has to pass before Vision wakes up.
 */
public final class Wake {
    public static final Pattern WAKE_ANYWHERE = Pattern.compile(
            "(?i)(?:\\b(?:hey|hay|hi|ok|okay)\\s+(?:vision|visual|wishing|divisions?)\\b|\\bvision\\b)");

    private static final Pattern WAKE_LEADING = Pattern.compile(
            "^\\s*(?:(?:hey|hay|hi|ok|okay)\\s+)?(?:vision|visual|wishing|divisions?)\\b[\\s,.:;-]*",
            Pattern.CASE_INSENSITIVE);

    private Wake() {}

    public static String normalize(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9\\s]", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    public static boolean contains(String text) {
        return text != null && WAKE_ANYWHERE.matcher(text).find();
    }

    public static boolean startsWithWake(String text) {
        return text != null && WAKE_LEADING.matcher(text).find();
    }

    /** Removes a leading "hey vision" (if present) and returns the remaining command. */
    public static String stripLeading(String text) {
        if (text == null) return "";
        Matcher m = WAKE_LEADING.matcher(text);
        if (m.find()) {
            return text.substring(m.end()).trim();
        }
        return text.trim();
    }

    /** Returns the text after the first wake phrase anywhere in the sentence. */
    public static String remainderAfterWake(String text) {
        if (text == null) return "";
        Matcher m = WAKE_ANYWHERE.matcher(text);
        if (m.find()) {
            return text.substring(m.end()).replaceAll("^[\\s,.:;-]+", "").trim();
        }
        return text.trim();
    }
}
