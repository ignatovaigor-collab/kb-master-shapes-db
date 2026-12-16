package com.knowledgecoach.kb.assigner.parentselector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.knowledgecoach.kb.assigner.common.target.TargetTableProfile;
import java.util.List;
import org.junit.jupiter.api.Test;

class TableComparatorTest {

    private static TargetTableProfile target(int rows, int columns, int controls, String text) {
        return new TargetTableProfile(1, "t", "label", rows, columns, rows * columns, controls, text);
    }

    private static KbTableProfile parent(int rows, int columns, int controls, String text) {
        return new KbTableProfile(1, "p", "label", rows, columns, rows * columns, controls, text);
    }

    @Test
    void identicalTablesScoreOne() {
        TableComparator.Comparison c = TableComparator.compare(
                List.of(target(4, 3, 0, "review procedure partner")), List.of(parent(4, 3, 2, "review procedure partner")));
        assertEquals(1.0, c.overallScore(), 1e-9);
        assertEquals(1, c.matchedTables());
        assertEquals(0, c.unmatchedTargetTables());
        assertEquals(0, c.unmatchedParentTables());
    }

    @Test
    void noTablesOnOneSideScoreZero() {
        TableComparator.Comparison none = TableComparator.compare(List.of(target(1, 1, 0, "x")), List.of());
        assertEquals(0.0, none.overallScore());
        assertEquals(1, none.unmatchedTargetTables());
        TableComparator.Comparison other = TableComparator.compare(List.of(), List.of(parent(1, 1, 0, "x")));
        assertEquals(1, other.unmatchedParentTables());
    }

    @Test
    void tablesArePairedOneToOneBestPairFirst() {
        List<TargetTableProfile> targets = List.of(
                target(4, 3, 0, "review procedure partner"), target(4, 3, 0, "review procedure partner"));
        TableComparator.Comparison c = TableComparator.compare(targets, List.of(parent(4, 3, 0, "review procedure partner")));
        assertEquals(1, c.matchedTables());
        assertEquals(1, c.unmatchedTargetTables());
        assertEquals(0, c.unmatchedParentTables());
        assertTrue(c.overallScore() < 1.0);
    }

    @Test
    void controlsInTheTargetAreComparedWithTheParent() {
        double compatible = TableComparator.compare(List.of(target(4, 3, 2, "alpha beta gamma")),
                List.of(parent(4, 3, 2, "alpha beta gamma"))).overallScore();
        double conflicting = TableComparator.compare(List.of(target(4, 3, 2, "alpha beta gamma")),
                List.of(parent(4, 3, 0, "alpha beta gamma"))).overallScore();
        assertEquals(1.0, compatible, 1e-9);
        assertEquals(0.915, conflicting, 1e-9);   // pair 0.58 + 0.32, no control share; 0.85 x 0.90 + 0.15 x 1 coverage
        assertTrue(conflicting < compatible);
    }

    @Test
    void disjointTextAndShapeIsNotAPlausibleMatch() {
        TableComparator.Comparison c = TableComparator.compare(
                List.of(target(1, 1, 0, "alpha beta gamma")), List.of(parent(20, 8, 0, "delta epsilon zeta")));
        assertEquals(0, c.matchedTables());
        assertEquals(1, c.unmatchedTargetTables());
        assertEquals(1, c.unmatchedParentTables());
    }
}
