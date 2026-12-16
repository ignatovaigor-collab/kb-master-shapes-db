package com.knowledgecoach.kb.assigner.parentselector;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Purpose: the ranking settings the Studio had hard-coded: a preferred KB title and target-to-parent form mappings.
 * Place: read from KB_Config/parent_ranking.json by the command line; passed to {@link ParentRanker}.
 * Contract: form codes compare in upper case, a target has at most one mapping, and unknown fields are rejected.
 * Verification: ParentRankerTest.
 */
public final class ParentRankingConfig {

    record OverrideEntry(String target, String parent, String reason) {}

    record Raw(String preferredTitle, List<OverrideEntry> overrides) {}

    private final String preferredTitle;
    private final Map<String, String> overrides;

    public ParentRankingConfig(String preferredTitle, Map<String, String> overrides) {
        this.preferredTitle = preferredTitle;
        Map<String, String> normalized = new LinkedHashMap<>();
        overrides.forEach((target, parent) -> normalized.put(target.toUpperCase(Locale.ROOT), parent.toUpperCase(Locale.ROOT)));
        this.overrides = Map.copyOf(normalized);
    }

    public static ParentRankingConfig none() {
        return new ParentRankingConfig(null, Map.of());
    }

    public static ParentRankingConfig load(Path file) throws IOException {
        Raw raw = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .readValue(file.toFile(), Raw.class);
        Map<String, String> overrides = new LinkedHashMap<>();
        for (OverrideEntry entry : raw.overrides() == null ? List.<OverrideEntry>of() : raw.overrides()) {
            if (entry.target() == null || entry.parent() == null) {
                throw new IllegalArgumentException("Override needs a target and a parent in " + file);
            }
            if (overrides.put(entry.target().toUpperCase(Locale.ROOT), entry.parent()) != null) {
                throw new IllegalArgumentException("Two overrides for " + entry.target() + " in " + file);
            }
        }
        return new ParentRankingConfig(raw.preferredTitle(), overrides);
    }

    /** The KB title whose documents get a score bonus, or null. */
    public String preferredTitle() {
        return preferredTitle;
    }

    /** The configured KB form code for a target form code, or null. */
    public String overrideFor(String targetCode) {
        return overrides.get(targetCode.toUpperCase(Locale.ROOT));
    }
}
