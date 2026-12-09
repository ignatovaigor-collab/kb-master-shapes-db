package com.knowledgecoach.kb.inputprocessor.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.stream.Stream;

/** File-system and JSON helpers shared by every step. */
public final class Files2 {

    /** Same configuration the manifests have always been written with. */
    public static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private Files2() {}

    public static void moveAtomically(Path source, Path destination) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE);
                return;
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(source, destination);
                return;
            } catch (FileSystemException e) {
                // Windows scanners can hold a freshly written folder open for a moment.
                if (attempt == 8) throw e;
                try {
                    Thread.sleep(250L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    public static void writeJsonAtomically(Path destination, Object value) throws IOException {
        Files.createDirectories(destination.getParent());
        Path temporary = destination.resolveSibling(destination.getFileName() + ".tmp");
        MAPPER.writeValue(temporary.toFile(), value);
        moveAtomically(temporary, destination);
    }

    public static void refuseExisting(Path path, String message) {
        if (Files.exists(path)) throw new IllegalStateException(message + ": " + path);
    }

    /** Deletes a directory tree, but only if it lies strictly inside the given root. */
    public static void deleteTreeInside(Path root, Path target) throws IOException {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path normalizedTarget = target.toAbsolutePath().normalize();
        if (!normalizedTarget.startsWith(normalizedRoot) || normalizedTarget.equals(normalizedRoot)) {
            throw new IllegalArgumentException("Refusing to delete outside " + normalizedRoot + ": " + normalizedTarget);
        }
        if (!Files.exists(normalizedTarget)) return;
        try (Stream<Path> walk = Files.walk(normalizedTarget)) {
            for (Path path : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(path);
            }
        }
    }

    /** Hard-links a file (no duplicate bytes on the same volume), falling back to a copy. */
    public static void linkOrCopy(Path existing, Path link) throws IOException {
        Files.createDirectories(link.getParent());
        try {
            Files.createLink(link, existing);
        } catch (IOException | UnsupportedOperationException e) {
            Files.copy(existing, link);
        }
    }
}
