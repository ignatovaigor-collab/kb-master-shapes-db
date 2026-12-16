package com.knowledgecoach.kb.assigner.parentselector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ParentRankingConfigTest {

    private static Path write(Path dir, String json) throws Exception {
        return Files.writeString(dir.resolve("parent_ranking.json"), json);
    }

    @Test
    void readsTheTitleAndTheMappingsCaseInsensitively(@TempDir Path dir) throws Exception {
        ParentRankingConfig config = ParentRankingConfig.load(write(dir, """
                {"preferredTitle": "Compilations",
                 "overrides": [{"target": "aid-202", "parent": "aid-201", "reason": "business-equivalent"}]}"""));
        assertEquals("Compilations", config.preferredTitle());
        assertEquals("AID-201", config.overrideFor("AID-202"));
        assertEquals("AID-201", config.overrideFor("aid-202"));
        assertNull(config.overrideFor("AID-303"));
    }

    @Test
    void aFileWithoutOverridesIsFine(@TempDir Path dir) throws Exception {
        assertNull(ParentRankingConfig.load(write(dir, "{}")).overrideFor("AID-202"));
    }

    @Test
    void duplicateOrIncompleteOverridesAreRejected(@TempDir Path dir) throws Exception {
        Path twice = write(dir, """
                {"overrides": [{"target": "A-1", "parent": "B-1"}, {"target": "a-1", "parent": "C-1"}]}""");
        assertThrows(IllegalArgumentException.class, () -> ParentRankingConfig.load(twice));
        Path partial = write(dir, "{\"overrides\": [{\"target\": \"A-1\"}]}");
        assertThrows(IllegalArgumentException.class, () -> ParentRankingConfig.load(partial));
    }

    @Test
    void unknownFieldsAreRejected(@TempDir Path dir) throws Exception {
        Path file = write(dir, "{\"preferedTitle\": \"typo\"}");
        assertThrows(UnrecognizedPropertyException.class, () -> ParentRankingConfig.load(file));
    }
}
