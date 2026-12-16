package com.knowledgecoach.kb.assigner.rulematcher.suggestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuleFamiliesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> KNOWN = Set.of("A", "B", "C", "D");

    private static Path file(Path dir, String json) throws IOException {
        Path file = dir.resolve("families.json");
        Files.writeString(file, json);
        return file;
    }

    @Test
    void anEnabledPairWorksBothWaysAndADisabledPairIsOnlyListed(@TempDir Path dir) throws Exception {
        RuleFamilies families = RuleFamilies.load(MAPPER, file(dir, "{\"pairs\":[{\"a\":\"A\",\"b\":\"B\",\"enabled\":true},"
                + "{\"a\":\"C\",\"b\":\"D\",\"enabled\":false}]}"), KNOWN);
        assertEquals(Set.of("B"), families.partnersOf("A"));
        assertEquals(Set.of("A"), families.partnersOf("B"));
        assertTrue(families.partnersOf("C").isEmpty());
        assertEquals(1, families.enabledPairs());
        assertEquals(12, families.fingerprint().length());
    }

    @Test
    void noFamiliesMeansEveryRuleStandsAlone() {
        RuleFamilies none = RuleFamilies.none();
        assertTrue(none.partnersOf("A").isEmpty());
        assertEquals(0, none.enabledPairs());
        assertEquals("none", none.fingerprint());
    }

    @Test
    void aBadFileIsRefusedWithAClearMessage(@TempDir Path dir) throws Exception {
        assertTrue(assertThrows(IOException.class, () -> RuleFamilies.load(MAPPER, file(dir, "{}"), KNOWN)).getMessage().contains("pairs"));
        assertTrue(assertThrows(IOException.class, () -> RuleFamilies.load(MAPPER,
                file(dir, "{\"pairs\":[{\"a\":\"A\",\"b\":\"Z\",\"enabled\":true}]}"), KNOWN)).getMessage().contains("Z"));
        assertTrue(assertThrows(IOException.class, () -> RuleFamilies.load(MAPPER,
                file(dir, "{\"pairs\":[{\"a\":\"A\",\"b\":\"A\",\"enabled\":true}]}"), KNOWN)).getMessage().contains("two different"));
        assertTrue(assertThrows(IOException.class, () -> RuleFamilies.load(MAPPER,
                file(dir, "{\"pairs\":[{\"a\":\"A\",\"b\":\"B\"}]}"), KNOWN)).getMessage().contains("enabled"));
    }

    @Test
    void theShippedFamilyFileNamesOnlyRulesOfTheCatalog() throws Exception {
        Path shipped = Path.of("..", "KB_Config", "rule_families.json");
        Path catalog = Path.of("..", "KB_Config", "catalogs", "Rule_Catalog.json");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isRegularFile(shipped) && Files.isRegularFile(catalog), "the shipped files are not here");
        Set<String> ids = new java.util.HashSet<>();
        MAPPER.readTree(catalog.toFile()).path("rules").forEach(r -> ids.add(r.path("ruleId").asText()));
        assertTrue(RuleFamilies.load(MAPPER, shipped, ids).enabledPairs() > 0);
    }
}
