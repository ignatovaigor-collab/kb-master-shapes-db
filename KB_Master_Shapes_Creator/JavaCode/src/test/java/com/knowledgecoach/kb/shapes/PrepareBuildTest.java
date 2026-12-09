package com.knowledgecoach.kb.shapes;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PrepareBuildTest {

    @TempDir
    Path dir;

    private Path inputBuild(String folder, String buildId) throws Exception {
        Path build = dir.resolve("in/staging").resolve(folder);
        Files.createDirectories(build.resolve("Enriched"));
        Files.createDirectories(build.resolve("validation"));
        Files.createDirectories(build.resolve("source_snapshot"));
        Files.writeString(build.resolve("source_manifest.json"), "{\"buildId\":\"" + buildId + "\"}");
        Files.writeString(build.resolve("enrichment_manifest.json"), "{}");
        Files.writeString(build.resolve("validation/completeness_manifest.json"), "{}");
        Files.writeString(build.resolve("source_snapshot/a.txt"), "snapshot");
        Files.writeString(build.resolve("Enriched/A-1_enriched.json"), "{\"code\":\"A-1\"}");
        return build;
    }

    @Test
    void copiesManifestsAndLinksEnrichedFilesWithoutTouchingTheInput() throws Exception {
        Path input = inputBuild("b1", "b1");
        Path work = dir.resolve("work");

        Path target = PrepareBuild.prepare(input, work);

        assertEquals(work.resolve("staging").resolve("b1").toAbsolutePath().normalize(), target);
        assertArrayEquals(Files.readAllBytes(input.resolve("source_manifest.json")),
                Files.readAllBytes(target.resolve("source_manifest.json")));
        assertEquals("snapshot", Files.readString(target.resolve("source_snapshot/a.txt")));
        assertEquals("{\"code\":\"A-1\"}", Files.readString(target.resolve("Enriched/A-1_enriched.json")));
        assertTrue(Files.isRegularFile(input.resolve("Enriched/A-1_enriched.json")));
    }

    @Test
    void refusesAnExistingWorkBuild() throws Exception {
        Path input = inputBuild("b1", "b1");
        Path work = dir.resolve("work");
        PrepareBuild.prepare(input, work);
        assertThrows(IllegalArgumentException.class, () -> PrepareBuild.prepare(input, work));
    }

    @Test
    void refusesFolderNameThatDiffersFromBuildId() throws Exception {
        Path input = inputBuild("folder", "other");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> PrepareBuild.prepare(input, dir.resolve("work")));
        assertTrue(error.getMessage().contains("differs from buildId"));
        assertFalse(Files.exists(dir.resolve("work/staging/other")));
    }

    @Test
    void refusesMissingParts() throws Exception {
        Path input = inputBuild("b1", "b1");
        Files.delete(input.resolve("validation/completeness_manifest.json"));
        assertThrows(IllegalArgumentException.class, () -> PrepareBuild.prepare(input, dir.resolve("work")));

        Path empty = dir.resolve("empty");
        Files.createDirectories(empty);
        assertThrows(IllegalArgumentException.class, () -> PrepareBuild.prepare(empty, dir.resolve("work")));
    }
}
