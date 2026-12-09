package com.knowledgecoach.kb.inputprocessor.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class DocumentCodeTest {

    @Test
    void extractsUpperCasedCodeFromFileName() {
        assertEquals("AUD-100", DocumentCode.of(Path.of("AUD-100 Tailoring Question Workpaper_CORE 20.docx")).orElseThrow());
        assertEquals("KBCR-902A", DocumentCode.of(Path.of("KBCR-902A Something.html")).orElseThrow());
        assertEquals("AID-201", DocumentCode.of(Path.of("aid-201 lower case.html")).orElseThrow());
    }

    @Test
    void ignoresFilesWithoutACode() {
        assertTrue(DocumentCode.of(Path.of("Risk Library.metadata.properties.xml")).isEmpty());
        assertTrue(DocumentCode.of(Path.of("notes.txt")).isEmpty());
    }

    @Test
    void familyIsThePrefixBeforeTheDash() {
        assertEquals("AUD", DocumentCode.family("AUD-100"));
        assertEquals("KBCR", DocumentCode.family("KBCR-902"));
        assertEquals("MISC", DocumentCode.family("nodash"));
    }
}
