package com.knowledgecoach.kb.assigner.rulematcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

class DocumentAlignmentPlannerTest {

    @Test
    void identicalSequencesPairOneToOne() {
        double[][] scores = {{1, 0, 0}, {0, 1, 0}, {0, 0, 1}};
        assertEquals(Map.of(0, 0, 1, 1, 2, 2), DocumentAlignmentPlanner.monotone(scores, 0.38));
    }

    @Test
    void anInsertedTargetRowIsSkippedWithoutShiftingTheRest() {
        double[][] scores = {{0.1, 0.1, 0.1}, {1, 0, 0}, {0, 1, 0}, {0, 0, 1}};
        assertEquals(Map.of(1, 0, 2, 1, 3, 2), DocumentAlignmentPlanner.monotone(scores, 0.38));
    }

    @Test
    void aMissingTargetRowLeavesTheSourceRowUnused() {
        double[][] scores = {{1, 0, 0}, {0, 0, 1}};
        assertEquals(Map.of(0, 0, 1, 2), DocumentAlignmentPlanner.monotone(scores, 0.38));
    }

    @Test
    void pairsBelowTheFloorAreNotMatched() {
        assertTrue(DocumentAlignmentPlanner.monotone(new double[][] {{0.2}}, 0.38).isEmpty());
    }

    @Test
    void crossingPairsAreNeverBothKept() {
        double[][] scores = {{0, 1}, {1, 0}};
        assertEquals(1, DocumentAlignmentPlanner.monotone(scores, 0.38).size());
    }

    @Test
    void emptyInputGivesNoPairs() {
        assertTrue(DocumentAlignmentPlanner.monotone(new double[0][0], 0.38).isEmpty());
    }
}
