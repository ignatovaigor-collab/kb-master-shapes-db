package com.knowledgecoach.kb.shapes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Titles and form-code prefixes the routing builder recognises.
 *
 * <p>A title is native to the prefixes listed for it. KBCR forms are shared across
 * {@code sharedKbcrTitles}; AID forms always stay scoped to their own title.</p>
 */
public final class RoutingConfig {

    private final Map<String, List<String>> nativePrefixesByTitle;
    private final List<String> sharedKbcrTitles;

    private RoutingConfig(Map<String, List<String>> nativePrefixesByTitle, List<String> sharedKbcrTitles) {
        this.nativePrefixesByTitle = nativePrefixesByTitle;
        this.sharedKbcrTitles = sharedKbcrTitles;
    }

    public static RoutingConfig load(Path file) throws IOException {
        JsonNode root = new ObjectMapper().readTree(file.toFile());
        Map<String, List<String>> titles = new LinkedHashMap<>();
        Set<String> seenPrefixes = new HashSet<>();
        for (JsonNode entry : root.path("titles")) {
            String title = entry.path("title").asText("");
            if (title.isBlank()) throw new IllegalArgumentException("Routing config: a title has no name");
            List<String> prefixes = new ArrayList<>();
            for (JsonNode prefix : entry.path("nativePrefixes")) {
                String value = prefix.asText("");
                if (!value.matches("[A-Z]{2,5}")) {
                    throw new IllegalArgumentException("Routing config: bad prefix '" + value + "' for " + title);
                }
                if (!seenPrefixes.add(value)) {
                    throw new IllegalArgumentException("Routing config: prefix " + value + " is used by two titles");
                }
                prefixes.add(value);
            }
            if (titles.put(title, Collections.unmodifiableList(prefixes)) != null) {
                throw new IllegalArgumentException("Routing config: duplicate title " + title);
            }
        }
        if (titles.isEmpty()) throw new IllegalArgumentException("Routing config: no titles");

        List<String> shared = new ArrayList<>();
        for (JsonNode title : root.path("sharedKbcrTitles")) {
            String value = title.asText("");
            if (!titles.containsKey(value)) {
                throw new IllegalArgumentException("Routing config: shared KBCR title " + value + " is not a title");
            }
            shared.add(value);
        }
        return new RoutingConfig(Collections.unmodifiableMap(titles), Collections.unmodifiableList(shared));
    }

    /** Titles in configuration order. */
    public List<String> titles() {
        return List.copyOf(nativePrefixesByTitle.keySet());
    }

    /** Native form-code prefixes without the dash; empty for an unknown title. */
    public List<String> nativePrefixes(String title) {
        return nativePrefixesByTitle.getOrDefault(title, List.of());
    }

    public List<String> sharedKbcrTitles() {
        return sharedKbcrTitles;
    }
}
