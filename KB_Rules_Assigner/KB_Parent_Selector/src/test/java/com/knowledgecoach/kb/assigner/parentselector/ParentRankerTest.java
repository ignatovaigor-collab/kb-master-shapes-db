package com.knowledgecoach.kb.assigner.parentselector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.knowledgecoach.kb.assigner.common.handoff.ParentCandidate;
import com.knowledgecoach.kb.assigner.common.target.TargetTableProfile;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ParentRankerTest {

    static final TargetTableProfile TARGET_TABLE =
            new TargetTableProfile(1, "t", "label", 4, 3, 12, 0, "review procedure partner");

    /** Documents 1 and 2 share the target's table; 3 has the same form code as 1 but no tables; 4 is unrelated. */
    static KbParentCatalog catalog() {
        KbTableProfile same = new KbTableProfile(1, "p", "label", 4, 3, 12, 0, "review procedure partner");
        return KbParentCatalog.of(List.of(
                new KbDocument(1, "Compilations", "CMP-101", "CMP", 1, 100, 0, 100, 5),
                new KbDocument(2, "Compilations", "AID-201", "AID", 1, 100, 0, 50, 5),
                new KbDocument(3, "Audit", "CMP-101", "CMP", 0, 10, 0, 10, 1),
                new KbDocument(4, "Reviews", "REV-900", "REV", 0, 10, 0, 5, 1)),
                Map.of(1L, List.of(same), 2L, List.of(same)));
    }

    static ParentRankingConfig config() {
        return new ParentRankingConfig("Compilations", Map.of("aid-202", "aid-201"));
    }

    @Test
    void sameFormCodeRanksFirstAndTheOrderFollowsTheScores() {
        List<ParentCandidate> ranked = new ParentRanker(catalog(), config()).rank("cmp-101", List.of(TARGET_TABLE), 10);
        assertEquals(List.of(1L, 2L, 3L, 4L), ranked.stream().map(ParentCandidate::documentId).toList());
        assertEquals(ParentCandidate.SAME_FORM_CODE, ranked.get(0).relationship());
        assertEquals(1.0, ranked.get(0).score(), 1e-9);
        assertEquals(1.0, ranked.get(0).structuralScore(), 1e-9);
        assertEquals(ParentCandidate.STRUCTURAL_SIMILARITY, ranked.get(1).relationship());
        assertEquals(0.96, ranked.get(1).score(), 1e-9);   // 0.88 + 0.08 preferred title; family differs
        assertEquals(0.4, ranked.get(2).score(), 1e-9);    // exact code, no tables: 0.35 + 0.05
        assertEquals(List.of(1, 2, 3, 4), ranked.stream().map(ParentCandidate::rank).toList());
    }

    @Test
    void aConfiguredMappingIsFlaggedForAnalystVerification() {
        List<ParentCandidate> ranked = new ParentRanker(catalog(), config()).rank("AID-202", List.of(TARGET_TABLE), 10);
        assertEquals(2L, ranked.get(0).documentId());
        assertEquals(ParentCandidate.ANALYST_MAPPING_REQUIRED, ranked.get(0).relationship());
        assertEquals(1.0, ranked.get(0).score(), 1e-9);
    }

    @Test
    void withoutAPreferredTitleTheBonusIsSmaller() {
        List<ParentCandidate> ranked =
                new ParentRanker(catalog(), ParentRankingConfig.none()).rank("CMP-101", List.of(TARGET_TABLE), 10);
        assertEquals(0.95, ranked.get(0).score(), 1e-9);   // 0.55 + 0.35 + 0.05
    }

    @Test
    void equalScoresFallBackToRuleInstancesThenFormCodeThenId() {
        KbParentCatalog tied = KbParentCatalog.of(List.of(
                new KbDocument(10, "Audit", "B-1", "B", 0, 0, 0, 5, 0),
                new KbDocument(11, "Audit", "A-1", "A", 0, 0, 0, 5, 0),
                new KbDocument(12, "Audit", "C-1", "C", 0, 0, 0, 9, 0)), Map.of());
        List<ParentCandidate> ranked = new ParentRanker(tied, ParentRankingConfig.none()).rank("X-1", List.of(TARGET_TABLE), 10);
        assertEquals(List.of(12L, 11L, 10L), ranked.stream().map(ParentCandidate::documentId).toList());
    }

    @Test
    void theLimitIsAppliedAndAtLeastOneIsReturned() {
        ParentRanker ranker = new ParentRanker(catalog(), config());
        assertEquals(2, ranker.rank("CMP-101", List.of(TARGET_TABLE), 2).size());
        assertEquals(1, ranker.rank("CMP-101", List.of(TARGET_TABLE), 0).size());
        assertEquals(4, ranker.rank("CMP-101", List.of(TARGET_TABLE), 99).size());
    }

    @Test
    void aTargetCodeIsRequired() {
        ParentRanker ranker = new ParentRanker(catalog(), config());
        assertThrows(IllegalArgumentException.class, () -> ranker.rank(" ", List.of(TARGET_TABLE), 5));
        assertThrows(IllegalArgumentException.class, () -> ranker.rank(null, List.of(TARGET_TABLE), 5));
    }
}
