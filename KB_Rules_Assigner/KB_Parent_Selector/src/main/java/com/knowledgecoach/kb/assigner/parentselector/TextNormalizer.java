package com.knowledgecoach.kb.assigner.parentselector;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** Text normalization of the Studio's table comparison: NFKC, lower case, letters and digits only, single spaces. */
final class TextNormalizer {

    private static final Pattern SPACE = Pattern.compile("\\s+");

    private TextNormalizer() {}

    static String normalizeText(String value) {
        if (value == null) return "";
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]+", " ");
        return SPACE.matcher(normalized).replaceAll(" ").trim();
    }
}
