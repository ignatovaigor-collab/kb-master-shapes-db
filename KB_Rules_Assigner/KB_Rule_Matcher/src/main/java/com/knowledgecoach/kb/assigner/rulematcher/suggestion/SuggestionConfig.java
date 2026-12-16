package com.knowledgecoach.kb.assigner.rulematcher.suggestion;

import java.util.HashSet;
import java.util.Set;

/**
 * Purpose: which rules the suggestion pass may offer and how many tables go into one model call.
 * Place: new in pass 3; the observed levels are the card confidence a rule needs, HIGH and MEDIUM by default.
 * Contract: gated levels (LOW, NONE) are offered only on request, and their suggestions need a quoted author comment.
 * Verification: SuggestCommandTest, SuggestionPacketSourceTest.
 */
public record SuggestionConfig(Set<String> allowedObserved, Set<String> gatedObserved, int maxTables, int maxChars) {

    public static final SuggestionConfig DEFAULT = new SuggestionConfig(Set.of("HIGH", "MEDIUM"), 12, 120_000);

    public SuggestionConfig {
        allowedObserved = Set.copyOf(allowedObserved);
        gatedObserved = Set.copyOf(gatedObserved);
        if (maxTables < 1 || maxChars < 1000) throw new IllegalArgumentException("maxTables and maxChars are too small");
    }

    public SuggestionConfig(Set<String> allowedObserved, int maxTables, int maxChars) {
        this(allowedObserved, Set.of(), maxTables, maxChars);
    }

    /** Offers the rules whose observed confidence is at least the given level. */
    public SuggestionConfig withMinimum(String level) {
        Set<String> allowed = switch (level) {
            case "HIGH" -> Set.of("HIGH");
            case "MEDIUM" -> Set.of("HIGH", "MEDIUM");
            case "LOW" -> Set.of("HIGH", "MEDIUM", "LOW");
            default -> throw new IllegalArgumentException("--min-confidence must be HIGH, MEDIUM or LOW, not " + level);
        };
        return new SuggestionConfig(allowed, gatedObserved, maxTables, maxChars);
    }

    /** Also offers the rarely used and never used rules (LOW and NONE), each only with a quoted author comment as evidence. */
    public SuggestionConfig withGated() {
        Set<String> gated = new HashSet<>(Set.of("LOW", "NONE"));
        gated.removeAll(allowedObserved);
        return new SuggestionConfig(allowedObserved, gated, maxTables, maxChars);
    }

    /** Every observed level whose rules are offered, with or without the comment requirement. */
    public Set<String> offeredObserved() {
        Set<String> all = new HashSet<>(allowedObserved);
        all.addAll(gatedObserved);
        return all;
    }
}
