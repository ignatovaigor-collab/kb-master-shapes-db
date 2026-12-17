package com.knowledgecoach.kb.assigner.common;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Purpose: tells a Word content-control placeholder ("Choose an item") from real cell text.
 * Place: shared by the markup validator and the HTML writer, which must agree on which cells are still empty.
 * Contract: matches the whole text after trimming, brackets, quotes and a final period; case does not matter.
 * Verification: PlaceholdersTest.
 */
public final class Placeholders {

    private static final Pattern PLACEHOLDER = Pattern.compile(
            "choose an item|choose all that apply|click or tap (here )?to enter (a date|text)|type to add (new item|finding)");

    private Placeholders() {}

    public static boolean isPlaceholder(String text) {
        if (text == null) return false;
        String t = text.replace('\u00a0', ' ').replaceAll("[<>\"\u201c\u201d]", " ").replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
        t = t.replaceAll("\\.+$", "").trim();
        return PLACEHOLDER.matcher(t).matches();
    }
}
