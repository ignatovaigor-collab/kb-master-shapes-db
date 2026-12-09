package com.knowledgecoach.kb.inputprocessor.common;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Files2Test {

    @Test
    void deletesATreeInsideTheRoot(@TempDir Path root) throws Exception {
        Path target = root.resolve("out/a/b");
        Files.createDirectories(target);
        Files.writeString(target.resolve("x.txt"), "x");

        Files2.deleteTreeInside(root, root.resolve("out"));

        assertFalse(Files.exists(root.resolve("out")));
        assertTrue(Files.exists(root));
    }

    @Test
    void refusesToDeleteTheRootOrAnythingOutsideIt(@TempDir Path root, @TempDir Path other) throws Exception {
        assertThrows(IllegalArgumentException.class, () -> Files2.deleteTreeInside(root, root));
        assertThrows(IllegalArgumentException.class, () -> Files2.deleteTreeInside(root, other));
        assertTrue(Files.exists(other));
    }

    @Test
    void linkOrCopyProducesAReadableFile(@TempDir Path dir) throws Exception {
        Path original = dir.resolve("a.json");
        Files.writeString(original, "{}");
        Path link = dir.resolve("sub/b.json");

        Files2.linkOrCopy(original, link);

        assertTrue(Files.readString(link).equals("{}"));
    }
}
