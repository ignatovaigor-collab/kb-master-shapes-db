package com.knowledgecoach.kb.inputprocessor.common;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The single definition of a CMS document code such as AUD-100, AID-201 or KBCR-902A. */
public final class DocumentCode {

    private static final Pattern PATTERN = Pattern.compile("(?i)^([A-Z]{2,5}-\\d{3}[A-Z]?)\\b");

    private DocumentCode() {}

    /** Extracts the upper-cased code from the start of a file name, if there is one. */
    public static Optional<String> of(Path file) {
        Matcher matcher = PATTERN.matcher(file.getFileName().toString());
        return matcher.find() ? Optional.of(matcher.group(1).toUpperCase(Locale.ROOT)) : Optional.empty();
    }

    /** The code's prefix before the dash (AUD, AID, KBA, ...), or MISC when there is none. */
    public static String family(String documentCode) {
        int dash = documentCode.indexOf('-');
        return dash > 0 ? documentCode.substring(0, dash).toUpperCase(Locale.ROOT) : "MISC";
    }
}
