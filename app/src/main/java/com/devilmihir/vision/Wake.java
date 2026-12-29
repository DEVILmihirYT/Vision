package com.devilmihir.vision;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Wake-word helpers. The wake word is simply "Vision" (no "hey" needed).
 * Vosk sometimes spells it slightly differently ("visual", "wishing",
 * "divisions"), so those variants are accepted too, but the enrolled-speaker
 * check still has to pass before Vision wakes up.
 */
public final class Wake {
    public static final Pattern WAKE_ANYWHERE = Pattern.compile(
            "(?i)(?:\\b(?:hey|hay|hi|ok|okay)\\s+)?(?:\\bvision\\b|\\bvisual\\b|\\bwishing\\b"
                    + "|\\bdivisions?\\b|\\bvishal\\b|\\bvishen\\b|\\bwejan\\b|\\bvision's\\b"
                    + "|\\bvisio\\b|\\bwision\\b|\\bwizion\\b|\\bvyzion\\b|\\bveesion\\b)");

    private static final Pattern WAKE_LEADING = Pattern.compile(
            "^\\s*(?:(?:hey|hay|hi|ok|okay)\\s+)?(?:vision|visual|wishing|divisions?|vishal|vishen|wejan"
                    + "|visio|wision|wizion|vyzion|veesion)"
                    + "(?:'s)?\\b[\\s,.:;-]*",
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

    /** Removes leading wake words ("Vision", "Hey Vision") and returns the remaining command. */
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
     * Returns the text around the first wake phrase. "Vision open YouTube" ->
     * "open YouTube"; "stop Vision" -> "stop"; "Vision" -> "".
     */
    public static String remainderAfterWake(String text) {
        if (text == null) return "";
        Matcher m = WAKE_ANYWHERE.matcher(text);
        if (m.find()) {
            String before = text.substring(0, m.start()).replaceAll("[\\s,.:;-]+$", "").trim();
            String after = text.substring(m.end()).replaceAll("^[\\s,.:;-]+", "").trim();
            if (before.isEmpty()) return after;
            if (after.isEmpty()) return before;
            return before + " " + after;
        }
        return text.trim();
    }
}
