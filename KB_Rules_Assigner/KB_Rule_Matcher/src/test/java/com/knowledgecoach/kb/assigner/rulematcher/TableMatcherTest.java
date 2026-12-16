package com.knowledgecoach.kb.assigner.rulematcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.knowledgecoach.kb.assigner.common.target.TargetTable;
import com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Candidate;
import com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.MatchResult;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TableMatcherTest {

    private final TableMatcher matcher = new TableMatcher();

    static TargetTable table(String normalized, String structural, String header) {
        return new TargetTable("t1", 1, "CANONICAL", 0, normalized, structural, "schema", header, "text-sig", "none",
                null, "options", "hier", "types", List.of(), Map.of(), Map.of());
    }

    static Candidate candidate(String shape, String normalized, String structural, String header, long tablePk) {
        return new Candidate(shape, "Compilations", "Compilations", normalized, structural, header, "none", "hier", 1, 1,
                tablePk, "T" + tablePk, 1, "AID-201", "Compilations", "text-sig", "options", "types");
    }

    @Test
    void anExactNormalizedSignatureScoresOneAndMatchesWithoutAMargin() {
        MatchResult result = matcher.match(table("sig-a", "rows=2;a|b", "h1 h2"),
                List.of(candidate("S1", "sig-a", "rows=2;a|b", "h1 h2", 1)), 0.90, 0.08, 5);
        assertEquals("MATCHED", result.decision());
        assertEquals(1.0, result.best().score());
    }

    @Test
    void withoutCandidatesThereIsNoMatch() {
        MatchResult result = matcher.match(table("sig-a", "rows=2;a|b", "h1"), List.of(), 0.90, 0.08, 5);
        assertEquals("NO_MATCH", result.decision());
        assertNull(result.best());
    }

    @Test
    void aSimilarButNotExactTableBelowTheThresholdIsAmbiguous() {
        MatchResult result = matcher.match(table("sig-a", "rows=2;a|b", "h1 h2"),
                List.of(candidate("S1", "sig-x", "rows=2;a|c", "h1 h2", 1)), 0.90, 0.08, 5);
        assertEquals("AMBIGUOUS", result.decision());
        assertEquals(0.8745, result.best().score(), 0.001);
    }

    @Test
    void aVeryDifferentTableIsNoMatch() {
        MatchResult result = matcher.match(table("sig-a", "rows=2;a|b", "h1 h2"),
                List.of(candidate("S1", "sig-x", "rows=9;x|y", "other words", 1)), 0.90, 0.08, 5);
        assertEquals("NO_MATCH", result.decision());
    }

    @Test
    void twoEquallyGoodCandidatesAreAmbiguousEvenAboveTheThreshold() {
        MatchResult result = matcher.match(table("sig-a", "rows=2;a|b", "h1 h2"),
                List.of(candidate("S1", "sig-x", "rows=2;a|c", "h1 h2", 1),
                        candidate("S2", "sig-y", "rows=2;a|c", "h1 h2", 2)), 0.80, 0.08, 5);
        assertEquals("AMBIGUOUS", result.decision());
        assertEquals(0.0, result.margin(), 1e-9);
    }

    @Test
    void theTopListIsCappedAndOrderedByScore() {
        MatchResult result = matcher.match(table("sig-a", "rows=2;a|b", "h1 h2"),
                List.of(candidate("S1", "sig-x", "rows=2;a|c", "h1 h2", 1),
                        candidate("S2", "sig-a", "rows=2;a|b", "h1 h2", 2),
                        candidate("S3", "sig-z", "rows=9;q", "zzz", 3)), 0.90, 0.08, 2);
        assertEquals(2, result.candidates().size());
        assertEquals("S2", result.candidates().get(0).candidate().shapeId());
        assertTrue(result.candidates().get(0).score() >= result.candidates().get(1).score());
        assertEquals("MATCHED", result.decision());
    }
}
