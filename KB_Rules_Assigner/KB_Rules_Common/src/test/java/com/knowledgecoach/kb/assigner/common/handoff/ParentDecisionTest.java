package com.knowledgecoach.kb.assigner.common.handoff;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ParentDecisionTest {

    private static ParentCandidate candidate() {
        return new ParentCandidate(1, 96L, "Compilations", "CMP-101", "CMP", 4, 300, 10, 132, 6,
                ParentCandidate.SAME_FORM_CODE, 0.91, 0.82, "Same form code");
    }

    private static ParentDecision decision(ParentDecision.Mode mode, Long parent, String analyst, String rationale) {
        return new ParentDecision(ParentDecision.SCHEMA, "CMP-101", mode, parent, parent == null ? null : "Compilations",
                parent == null ? null : "CMP-101", "SAME_FORM_CODE", 0.91, 0.82, analyst, rationale, "b1", "a".repeat(64),
                "2026-12-09T10:00:00Z", List.of(candidate()));
    }

    @Test
    void roundTripsThroughAFile(@TempDir Path dir) throws Exception {
        ParentDecision original = decision(ParentDecision.Mode.RECOMMENDED, 96L, null, null);
        Path file = dir.resolve("sub").resolve("CMP-101.parent.json");
        HandoffJson.write(file, original);
        assertEquals(original, HandoffJson.read(file, ParentDecision.class));
        assertEquals(false, Files.exists(dir.resolve("sub").resolve("CMP-101.parent.json.tmp")));
    }

    @Test
    void confirmedNeedsAnAnalystAndARationale() {
        assertThrows(IllegalArgumentException.class, () -> decision(ParentDecision.Mode.CONFIRMED, 96L, " ", "x"));
        assertThrows(IllegalArgumentException.class, () -> decision(ParentDecision.Mode.CONFIRMED, 96L, "ann", null));
        decision(ParentDecision.Mode.CONFIRMED, 96L, "ann", "same form, last year");
    }

    @Test
    void noValidParentNamesNoParentAndNeedsAnAnalyst() {
        assertThrows(IllegalArgumentException.class, () -> decision(ParentDecision.Mode.NO_VALID_PARENT, 96L, "ann", "none"));
        assertThrows(IllegalArgumentException.class, () -> decision(ParentDecision.Mode.NO_VALID_PARENT, null, null, null));
        decision(ParentDecision.Mode.NO_VALID_PARENT, null, "ann", "new form, no predecessor");
    }

    @Test
    void aParentModeNeedsAParent() {
        assertThrows(IllegalArgumentException.class, () -> decision(ParentDecision.Mode.RECOMMENDED, null, null, null));
    }

    @Test
    void anUnknownFieldInAFileIsRejected(@TempDir Path dir) throws Exception {
        String valid = HandoffJson.toJson(decision(ParentDecision.Mode.RECOMMENDED, 96L, null, null));
        Path file = dir.resolve("bad.json");
        Files.writeString(file, valid.substring(0, valid.lastIndexOf('}')) + ", \"surprise\": 1}");
        assertThrows(UnrecognizedPropertyException.class, () -> HandoffJson.read(file, ParentDecision.class));
    }
}
