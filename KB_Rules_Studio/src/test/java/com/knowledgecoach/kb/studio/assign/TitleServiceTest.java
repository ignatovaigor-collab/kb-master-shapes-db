package com.knowledgecoach.kb.studio.assign;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TitleServiceTest {

    private static void touch(Path file) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "x");
    }

    @Test
    void theHtmlOfADocumentIsTheOneFileThatStartsWithItsCode(@TempDir Path dir) throws Exception {
        touch(dir.resolve("enriched/T/AID/AID-837_enriched.json"));
        touch(dir.resolve("enriched/T/AID/AID-8370_enriched.json"));
        touch(dir.resolve("enriched/T/CMP/CMP-101_enriched.json"));
        touch(dir.resolve("enriched/T/CMP/CMP-102_enriched.json"));
        touch(dir.resolve("enriched/T/CMP/bad name_enriched.json"));
        touch(dir.resolve("enriched/T/CMP/notes.txt"));
        touch(dir.resolve("html/a/AID-837 Var Int.html"));
        touch(dir.resolve("html/a/AID-8370 Other.html"));
        touch(dir.resolve("html/b/cmp-101 two.html"));
        touch(dir.resolve("html/b/CMP-101 three.html"));

        List<TitleStore.Target> targets = TitleService.scan(dir.resolve("enriched"), dir.resolve("html"));
        java.util.Map<String, String> html = new java.util.HashMap<>();
        for (TitleStore.Target t : targets) html.put(t.code(), t.htmlPath());

        assertEquals(java.util.Set.of("AID-837", "AID-8370", "CMP-101", "CMP-102"), html.keySet());
        assertTrue(html.get("AID-837").endsWith("AID-837 Var Int.html"), "a longer code is not a match");
        assertTrue(html.get("AID-8370").endsWith("AID-8370 Other.html"));
        assertNull(html.get("CMP-101"), "two files match, so none is chosen");
        assertNull(html.get("CMP-102"), "no file matches");
    }

    @Test
    void aFolderThatIsNotUnderTheWorkFolderIsNeverDeleted(@TempDir Path dir) throws Exception {
        Path work = dir.resolve("work");
        Path outside = dir.resolve("outside");
        touch(outside.resolve("keep.txt"));
        touch(work.resolve("titles/t/root/old.txt"));

        assertThrows(IllegalStateException.class, () -> TitleService.deleteInside(work, outside));
        assertThrows(IllegalStateException.class, () -> TitleService.deleteInside(work, work));
        assertThrows(IllegalStateException.class, () -> TitleService.deleteInside(work, work.resolve("../outside")));
        TitleService.deleteInside(work, work.resolve("titles/t/root"));

        assertTrue(Files.exists(outside.resolve("keep.txt")));
        assertTrue(!Files.exists(work.resolve("titles/t/root")));
    }

    @Test
    void namesAndTextsAreChecked() {
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();

        assertEquals("2025-cira-compilations", Names.slug("  2025 CIRA / Compilations! "));
        assertThrows(IllegalArgumentException.class, () -> Names.slug("!!!"));
        assertTrue(Names.safe("AID-837") && Names.safe("a.b_c-1"));
        assertTrue(!Names.safe("..") && !Names.safe("a/b") && !Names.safe("a b") && !Names.safe("-x") && !Names.safe(null) && !Names.safe(""));
        assertEquals("ok text", Names.text(mapper.createObjectNode().put("t", "  ok text "), "t", 20));
        for (String bad : List.of("", "   ", "--x", "a\nb", "say \"hi\"", "x".repeat(21))) {
            assertThrows(IllegalArgumentException.class, () -> Names.text(mapper.createObjectNode().put("t", bad), "t", 20), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> Names.text(mapper.createObjectNode().put("t", 5), "t", 20));
    }
}
