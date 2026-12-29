package com.devilmihir.vision;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Wake-word helpers. The wake word is strictly "Vision" only — "Hey Vision",
 * "Hi Vision" and "Ok Vision" are intentionally rejected. Common single-word
 * Vosk mishearings of "Vision" (e.g. "visio", "wision", "vishen") are still
 * accepted, and the enrolled-speaker check must always pass before waking.
 */
public final class Wake {
    public static final Pattern WAKE_ANYWHERE = Pattern.compile(
            "(?i)(?:\\bvision\\b|\\bvisual\\b|\\bwishing\\b"
                    + "|\\bdivisions?\\b|\\bvishen\\b|\\bwejan\\b|\\bvision's\\b"
                    + "|\\bvisio\\b|\\bwision\\b|\\bwizion\\b|\\bvyzion\\b|\\bveesion\\b)");

    private static final Pattern WAKE_LEADING = Pattern.compile(
            "^\\s*(?:vision|visual|wishing|divisions?|vishen|wejan"
                    + "|visio|wision|wizion|vyzion|veesion)"
                    + "(?:'s)?\\b[\\s,.:;-]*",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern GREETING_PREFIX = Pattern.compile(
            "(?i)(?:^|\\s)(?:hey|hay|hi|hello|ok|okay)[\\s,.:;-]*$");

    private Wake() {}

    public static String normalize(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9\\s]", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    /** True only when "Vision" appears without a preceding greeting ("hey/hi/ok/okay"). */
    private static boolean isGreetingPrefixed(String text, int matchStart) {
        if (matchStart <= 0) return false;
        String before = text.substring(0, matchStart);
        return GREETING_PREFIX.matcher(before).find();
    }

    /** Finds the first valid standalone "Vision" match, ignoring "hey/hi/ok vision". */
    private static Matcher findValidWake(String text) {
        if (text == null) return null;
        Matcher m = WAKE_ANYWHERE.matcher(text);
        while (m.find()) {
            if (!isGreetingPrefixed(text, m.start())) {
                return m;
            }
        }
        return null;
    }

    public static boolean contains(String text) {
        return findValidWake(text) != null;
    }

    public static boolean startsWithWake(String text) {
        return text != null && WAKE_LEADING.matcher(text).find();
    }

    /** Removes leading "Vision" wake words and returns the remaining command. */
    public static String stripLeading(String text) {
        if (text == null) return "";
        String cur = text.trim();
        for (int i = 0; i < 3; i++) {
            Matcher m = WAKE_LEADING.matcher(cur);
            if (!m.find()) break;
            String next = cur.substring(m.end()).trim();
            if (next.equals(cur)) break;
            cur = next;
        }
        return cur;
    }

    /**
     * Returns the text around the first valid wake word. "Vision open YouTube" ->
     * "open YouTube"; "stop Vision" -> "stop"; "Vision" -> "".
     */
    public static String remainderAfterWake(String text) {
        if (text == null) return "";
        Matcher m = findValidWake(text);
        if (m != null) {
            String before = text.substring(0, m.start()).replaceAll("[\\s,.:;-]+$", "").trim();
            String after = text.substring(m.end()).replaceAll("^[\\s,.:;-]+", "").trim();
            if (before.isEmpty()) return after;
            if (after.isEmpty()) return before;
            return before + " " + after;
        }
        return text.trim();
    }
}
