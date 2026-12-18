package com.knowledgecoach.kb.assigner.rulematcher.judgement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class PromptCatalogTest {

    @Test
    void passOneLoadsItsPromptAndSchemaFromTheResources() throws Exception {
        PromptCatalog catalog = PromptCatalog.placement(new ObjectMapper());
        assertEquals("kz-6", catalog.version());
        assertEquals("final_judgement", catalog.schemaName());
        assertTrue(catalog.systemPrompt().length() > 1000);
        assertTrue(catalog.schema().has("properties") || catalog.schema().has("type"));
        assertEquals(64, catalog.hash().length());
    }

    @Test
    void passTwoLoadsItsPromptAndSchemaFromTheResources() throws Exception {
        PromptCatalog catalog = PromptCatalog.extension(new ObjectMapper());
        assertEquals("ext-1", catalog.version());
        assertEquals("ext_check", catalog.schemaName());
        assertTrue(catalog.systemPrompt().contains("Extension check"));
        assertEquals("candId", catalog.schema().path("properties").path("decisions").path("items").path("required").get(0).asText());
        assertTrue(!catalog.hash().equals(PromptCatalog.placement(new ObjectMapper()).hash()));
    }

    @Test
    void passThreeLoadsItsPromptAndSchemaAndFitsTheCandidateUnitFields() throws Exception {
        PromptCatalog catalog = PromptCatalog.suggestion(new ObjectMapper());
        assertEquals("sugg-2", catalog.version());
        assertEquals("suggestion_check", catalog.schemaName());
        assertTrue(catalog.systemPrompt().contains("Rule suggestion"));
        assertEquals("candId", catalog.schema().path("properties").path("decisions").path("items").path("required").get(0).asText());
        assertEquals("candidates", PassSpec.SUGGESTION.unitsField());
        assertEquals("SUGGESTION", PassSpec.SUGGESTION.passKind());
        assertTrue(PassSpec.SUGGESTION.userMessage("X-1", "{}").startsWith("Document X-1. Decide every table"));
        assertNotEquals(catalog.hash(), PromptCatalog.extension(new ObjectMapper()).hash());
    }

    @Test
    void passFourLoadsItsPromptAndSchemaAndItsUnitIsATableWindow() throws Exception {
        PromptCatalog catalog = PromptCatalog.markup(new ObjectMapper());
        assertEquals("mk-2", catalog.version());
        assertEquals("markup_check", catalog.schemaName());
        assertTrue(catalog.systemPrompt().contains("Rule markup judgement"));
        assertEquals("T", catalog.schema().path("properties").path("tables").path("items").path("required").get(0).asText());
        assertEquals("MARKUP", PassSpec.MARKUP.passKind());
        assertTrue(PassSpec.MARKUP.userMessage("X-1", "{}").startsWith("Document X-1. Decide every table window"));
        assertNotEquals(catalog.hash(), PromptCatalog.suggestion(new ObjectMapper()).hash());
    }

    @Test
    void theHashChangesWithThePromptOrTheSchema() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        PromptCatalog a = new PromptCatalog("v", "s", "prompt", mapper.readTree("{\"a\":1}"));
        PromptCatalog sameAsA = new PromptCatalog("v", "s", "prompt", mapper.readTree("{\"a\":1}"));
        assertEquals(a.hash(), sameAsA.hash());
        assertNotEquals(a.hash(), new PromptCatalog("v", "s", "prompt2", mapper.readTree("{\"a\":1}")).hash());
        assertNotEquals(a.hash(), new PromptCatalog("v", "s", "prompt", mapper.readTree("{\"a\":2}")).hash());
    }
}
