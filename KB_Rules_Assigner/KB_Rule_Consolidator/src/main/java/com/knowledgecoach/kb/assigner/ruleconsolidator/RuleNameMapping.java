package com.knowledgecoach.kb.assigner.ruleconsolidator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Purpose: what to do with rule ids that the rule catalog and the KB do not name the same way, keyed by rule id.
 * Place: configuration read by the consolidator; the Studio had no such step, the two lists were simply different.
 * Contract: FLAG keeps the item in the export but puts it in lane FLAGGED; SKIP leaves it out; unlisted ids pass.
 * Verification: ConsolidatorTest.
 */
public final class RuleNameMapping {

    public enum Action { FLAG, SKIP }

    public record Entry(Action action, String note) {}

    public static final RuleNameMapping EMPTY = new RuleNameMapping(Map.of());

    private final Map<String, Entry> entries;

    private RuleNameMapping(Map<String, Entry> entries) {
        this.entries = entries;
    }

    /** A missing path means no mapping; a file that is given but unreadable or invalid is an error. */
    public static RuleNameMapping load(Path file, ObjectMapper mapper) throws IOException {
        if (file == null) return EMPTY;
        if (!Files.isRegularFile(file)) throw new IllegalArgumentException("Rule mapping file not found: " + file);
        Map<String, Entry> entries = new LinkedHashMap<>();
        JsonNode rules = mapper.readTree(Files.readString(file)).path("rules");
        rules.fields().forEachRemaining(e -> {
            String action = e.getValue().path("action").asText("");
            try {
                entries.put(e.getKey(), new Entry(Action.valueOf(action), e.getValue().path("note").asText("")));
            } catch (IllegalArgumentException bad) {
                throw new IllegalArgumentException("Rule " + e.getKey() + ": action must be FLAG or SKIP, not '" + action + "'");
            }
        });
        return new RuleNameMapping(entries);
    }

    /** The entry for a rule id, or null when the rule is not listed. */
    public Entry entry(String ruleId) {
        return ruleId == null ? null : entries.get(ruleId);
    }

    public int size() {
        return entries.size();
    }
}
