package com.knowledgecoach.kb.studio.assign;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.regex.Pattern;

/**
 * Purpose: checks and cleans names and texts from the browser before they reach a file path or a command line.
 * Place: used by TitleService and AssignService; a rejected value is an IllegalArgumentException (HTTP 400).
 * Contract: a safe name starts with a letter or digit, then '.', '_' and '-'; texts have no control characters or '"'.
 * Verification: TitleServiceTest, AssignFlowTest.
 */
public final class Names {

    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,79}");

    private Names() {}

    public static boolean safe(String name) {
        return name != null && SAFE.matcher(name).matches();
    }

    /** A code or id from a URL; anything else is treated as not found by the caller. */
    public static String requireSafe(String name, String what) {
        if (!safe(name)) throw new IllegalArgumentException(what + " may only use letters, digits, '.', '_' and '-'");
        return name;
    }

    /** Lower-case letters and digits joined by '-', at most 60 characters. */
    public static String slug(String name) {
        String slug = name.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (slug.length() > 60) slug = slug.substring(0, 60).replaceAll("-+$", "");
        if (slug.isEmpty()) throw new IllegalArgumentException("The name needs at least one letter or digit");
        return slug;
    }

    /** A required text field: trimmed, 1..max characters, no control characters, and not starting with "--". */
    public static String text(JsonNode body, String field, int max) {
        JsonNode node = body.path(field);
        String value = node.isTextual() ? node.asText().trim() : "";
        if (value.isEmpty()) throw new IllegalArgumentException("Missing " + field);
        if (value.length() > max) throw new IllegalArgumentException(field + " is longer than " + max + " characters");
        if (value.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException(field + " has control characters");
        if (value.indexOf('"') >= 0) throw new IllegalArgumentException(field + " must not contain double quotes (use single quotes)");
        if (value.startsWith("--")) throw new IllegalArgumentException(field + " must not start with '--'");
        return value;
    }
}
