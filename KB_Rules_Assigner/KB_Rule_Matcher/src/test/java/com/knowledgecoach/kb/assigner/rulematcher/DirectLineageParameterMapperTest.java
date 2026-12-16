package com.knowledgecoach.kb.assigner.rulematcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.knowledgecoach.kb.assigner.common.target.TargetCell;
import com.knowledgecoach.kb.assigner.common.target.TargetDocument;
import com.knowledgecoach.kb.assigner.common.target.TargetRow;
import com.knowledgecoach.kb.assigner.common.target.TargetTable;
import com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Candidate;
import com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.DirectParameter;
import com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.DirectParameterMapping;
import com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.DirectRuleInstance;
import com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.MatchResult;
import com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.ScoredCandidate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DirectLineageParameterMapperTest {

    private final DirectLineageParameterMapper mapper = new DirectLineageParameterMapper();

    private static TargetCell cell(String id, int row, int column, String text, String control) {
        return new TargetCell(id, row, column, 1, 1, text, control, List.of());
    }

    /** Target table t1: row 1 "question" / blank, row 2 "partner" / blank; the control of c22 is configurable. */
    private static DocumentAlignmentPlanner.TableAlignment alignment(String controlOfC22, TargetDocument[] holder) {
        TargetCell c11 = cell("c11", 1, 1, "question", "none");
        TargetCell c12 = cell("c12", 1, 2, "", "none");
        TargetCell c21 = cell("c21", 2, 1, "partner", "none");
        TargetCell c22 = cell("c22", 2, 2, "", controlOfC22);
        TargetRow r1 = new TargetRow("r1", 1, "HEADER", List.of(c11, c12));
        TargetRow r2 = new TargetRow("r2", 2, "INPUT", List.of(c21, c22));
        TargetTable table = new TargetTable("t1", 1, "CANONICAL", 0, "n", "rows=2;a|b", "s", "h", "t", "none", null, "o",
                "hier", "types", List.of(r1, r2), Map.of(), Map.of());
        holder[0] = new TargetDocument("AID-202", "Compilations", "landlord:aid-202", null, "x.json", "sha", "{}",
                List.of(table), List.of(), false);
        Candidate source = new Candidate("S1", "Compilations", "Compilations", "n", "rows=2;a|b", "h", "none", "hier", 1, 1,
                1, "T1", 1, "AID-201", "Compilations", "t", "o", "types");
        MatchResult match = new MatchResult("MATCHED", new ScoredCandidate(source, 1.0, Map.of("exactShape", 1.0)), null,
                1.0, List.of(), Map.of());
        DocumentAlignmentPlanner.ObjectMap objects = new DocumentAlignmentPlanner.ObjectMap(table,
                Map.of(1, r1, 2, r2), Map.of("1:1", c11, "1:2", c12, "2:1", c21, "2:2", c22),
                Map.of("R2", 1.0, "C2:2", 0.9), 2, 4);
        return new DocumentAlignmentPlanner.TableAlignment(table, match, objects);
    }

    private static DirectParameter parameter(long pk, String resolution, boolean nullable, Long referencedObjectPk,
            Integer table, Integer row, Integer cell, String expectedControl) {
        return new DirectParameter(pk, 1, 1, (int) pk, 0, "Target", nullable, resolution, "{\"objectId\":\"C22\"}", null,
                null, referencedObjectPk, 1L, null, 1L, "C22", "table_cell", "CANONICAL", 7, table, row, cell, "partner",
                expectedControl);
    }

    private static DirectRuleInstance rule(DirectParameter... parameters) {
        return new DirectRuleInstance(1, 1, "RI-1", "R-1", "Rule one", "cat", "human", 1L, 1, List.of(),
                List.of(parameters));
    }

    private List<DirectParameterMapping> map(String controlOfC22, DirectParameter... parameters) {
        TargetDocument[] holder = new TargetDocument[1];
        DocumentAlignmentPlanner.TableAlignment alignment = alignment(controlOfC22, holder);
        return mapper.map(holder[0], rule(parameters), new DocumentAlignmentPlanner.Plan(List.of(alignment)));
    }

    @Test
    void aValueThatIsNotAReferenceIsPreserved() {
        DirectParameterMapping mapping = map("none", parameter(1, "NOT_REFERENCE", false, null, null, null, null, null)).get(0);
        assertEquals("PRESERVED_VALUE", mapping.status());
        assertTrue(mapping.complete());
    }

    @Test
    void aMissingObjectIsPreservedAsNullOnlyWhenTheParameterMayBeNull() {
        assertEquals("PRESERVED_NULL",
                map("none", parameter(1, "RESOLVED_OBJECT", true, null, null, null, null, null)).get(0).status());
        DirectParameterMapping required = map("none", parameter(1, "RESOLVED_OBJECT", false, null, null, null, null, null)).get(0);
        assertEquals("MISSING", required.status());
        assertFalse(required.complete());
    }

    @Test
    void aCellOfAnAlignedTableMapsToTheAlignedTargetCell() {
        DirectParameterMapping mapping = map("none", parameter(1, "RESOLVED_OBJECT", false, 7L, 1, 2, 2, null)).get(0);
        assertEquals("MAPPED", mapping.status());
        assertEquals("c22", mapping.targetObjectId());
        assertEquals("SEMANTIC_SEQUENCE_ALIGNMENT", mapping.method());
        assertEquals(0.9, mapping.score(), 1e-9);
    }

    @Test
    void aCellOfATableWithoutAlignmentIsMissing() {
        DirectParameterMapping mapping = map("none", parameter(1, "RESOLVED_OBJECT", false, 7L, 2, 1, 1, null)).get(0);
        assertEquals("MISSING", mapping.status());
        assertNull(mapping.targetObjectId());
    }

    @Test
    void aControlThatTheCleanTargetLacksIsMarkedForReconstruction() {
        DirectParameterMapping mapping = map("none", parameter(1, "RESOLVED_OBJECT", false, 7L, 1, 2, 2, "singleSelect:Yes|No")).get(0);
        assertEquals("MAPPED_CONTROL_CREATION_REQUIRED", mapping.status());
        assertEquals("c22", mapping.targetObjectId());
        assertTrue(mapping.complete());
    }

    @Test
    void aDifferentControlOnTheTargetIsAConflict() {
        DirectParameterMapping mapping = map("text:", parameter(1, "RESOLVED_OBJECT", false, 7L, 1, 2, 2, "singleSelect:Yes|No")).get(0);
        assertEquals("CONTROL_CONFLICT", mapping.status());
        assertFalse(mapping.complete());
    }

    @Test
    void aMatchingControlIsMappedNormally() {
        DirectParameterMapping mapping = map("singleSelect:Yes|No",
                parameter(1, "RESOLVED_OBJECT", false, 7L, 1, 2, 2, "singleSelect:Yes|No")).get(0);
        assertEquals("MAPPED", mapping.status());
    }

    @Test
    void aRuleIsCompleteOnlyWhenEveryParameterIsResolved() {
        List<DirectParameterMapping> mappings = map("none",
                parameter(1, "NOT_REFERENCE", false, null, null, null, null, null),
                parameter(2, "RESOLVED_OBJECT", false, 7L, 2, 1, 1, null));
        assertFalse(mapper.complete(mappings));
        assertEquals(List.of("PRESERVED_VALUE", "MISSING"), mappings.stream().map(DirectParameterMapping::status).toList());
    }
}
