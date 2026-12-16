package com.knowledgecoach.kb.assigner.common.handoff;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SiblingIndexTest {

    @Test
    void anIndexIsWrittenAndReadBackAndFoundByParentAndByCode(@TempDir Path dir) throws Exception {
        SiblingIndex index = new SiblingIndex(List.of(
                new SiblingIndex.Sibling("CMP-100", 95, "/t/CMP-100_enriched.json", "/h/CMP-100.html", "/m/CMP-100.xml"),
                new SiblingIndex.Sibling("CMP-101", 96, "/t/CMP-101_enriched.json", null, null)));
        Path file = dir.resolve("siblings.json");

        HandoffJson.write(file, index);
        SiblingIndex read = SiblingIndex.read(file);

        assertEquals(index, read);
        assertEquals(List.of("CMP-100"), read.ofParent(95).stream().map(SiblingIndex.Sibling::code).toList());
        assertEquals(0, read.ofParent(1).size());
        assertEquals(96, read.byCode("cmp-101").parentDocumentId());
        assertNull(read.byCode("NOPE"));
        assertNull(read.byCode("CMP-101").html());
    }

    @Test
    void anUnknownFieldIsNoticedAndAMissingListIsEmpty(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("a.json"), "{\"siblings\":[{\"code\":\"X\",\"parentDocumentId\":1,\"other\":2}]}");

        assertThrows(UnrecognizedPropertyException.class, () -> SiblingIndex.read(file));
        assertEquals(0, SiblingIndex.read(Files.writeString(dir.resolve("b.json"), "{}")).siblings().size());
    }
}
