package com.knowledgecoach.kb.assigner.parentselector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.handoff.ParentDecision;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class ParentPolicyTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-09T10:00:00Z"), ZoneOffset.UTC);
    private static final KbDatabase.BuildInfo BUILD =
            new KbDatabase.BuildInfo("kb-1", "VALIDATING", "2026-12-08", false, "c".repeat(64));

    private static ParentPolicy policy() {
        KbParentCatalog catalog = ParentRankerTest.catalog();
        return new ParentPolicy(new ParentRanker(catalog, ParentRankerTest.config()), catalog, BUILD, CLOCK);
    }

    @Test
    void recommendTakesTheTopCandidateAndSaysItIsNotConfirmed() {
        ParentDecision d = policy().recommend("CMP-101", List.of(ParentRankerTest.TARGET_TABLE));
        assertEquals(ParentDecision.Mode.RECOMMENDED, d.mode());
        assertEquals(1L, d.parentDocumentId());
        assertNull(d.analyst());
        assertTrue(d.rationale().contains("not confirmed"));
        assertEquals("kb-1", d.kbBuildId());
        assertEquals("c".repeat(64), d.kbManifestSha256());
        assertEquals("2026-12-09T10:00:00Z", d.decidedAt());
        assertEquals(4, d.candidates().size());
    }

    @Test
    void confirmByIdOverridesTheRanking() {
        ParentDecision d = policy().confirm("CMP-101", List.of(ParentRankerTest.TARGET_TABLE), "4", "ann", "analyst knows");
        assertEquals(ParentDecision.Mode.CONFIRMED, d.mode());
        assertEquals(4L, d.parentDocumentId());
        assertEquals("REV-900", d.parentFormCode());
        assertEquals("ann", d.analyst());
    }

    @Test
    void confirmByFormCodeNeedsAnUnambiguousCode() {
        ParentPolicy policy = policy();
        ParentDecision d = policy.confirm("CMP-101", List.of(ParentRankerTest.TARGET_TABLE), "aid-201", "ann", "ok");
        assertEquals(2L, d.parentDocumentId());
        IllegalArgumentException ambiguous = assertThrows(IllegalArgumentException.class,
                () -> policy.confirm("CMP-101", List.of(ParentRankerTest.TARGET_TABLE), "CMP-101", "ann", "ok"));
        assertTrue(ambiguous.getMessage().contains("name one by id"), ambiguous.getMessage());
    }

    @Test
    void confirmRejectsUnknownParentsAndMissingAnalysts() {
        ParentPolicy policy = policy();
        List<com.knowledgecoach.kb.assigner.common.target.TargetTableProfile> tables = List.of(ParentRankerTest.TARGET_TABLE);
        assertThrows(IllegalArgumentException.class, () -> policy.confirm("CMP-101", tables, "999", "ann", "ok"));
        assertThrows(IllegalArgumentException.class, () -> policy.confirm("CMP-101", tables, "ZZZ-1", "ann", "ok"));
        assertThrows(IllegalArgumentException.class, () -> policy.confirm("CMP-101", tables, " ", "ann", "ok"));
        assertThrows(IllegalArgumentException.class, () -> policy.confirm("CMP-101", tables, "1", "", "ok"));
        assertThrows(IllegalArgumentException.class, () -> policy.confirm("CMP-101", tables, "1", "ann", null));
    }

    @Test
    void noValidParentNamesNoParentButKeepsTheEvidence() {
        ParentDecision d = policy().noValidParent("cmp-101", List.of(ParentRankerTest.TARGET_TABLE), "ann", "new form");
        assertEquals(ParentDecision.Mode.NO_VALID_PARENT, d.mode());
        assertNull(d.parentDocumentId());
        assertEquals("CMP-101", d.targetCode());
        assertEquals(4, d.candidates().size());
    }
}
