package com.knowledgecoach.kb.shapes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Creates the working copy of an input build under {@code <work>/staging/<buildId>}.
 *
 * <p>The stage tools expect the manifests, enriched files and their own reports in one build folder.
 * Working on a copy keeps the input build untouched: manifests and snapshots are copied byte for byte,
 * enriched files are hard-linked (copied when linking is not possible).</p>
 */
final class PrepareBuild {

    private static final List<String> MANIFEST_FILES = List.of(
            "source_manifest.json", "source_report.md", "enrichment_manifest.json", "enrichment_report.md");
    private static final List<String> HASHED_FILES = List.of(
            "source_manifest.json", "enrichment_manifest.json", "validation/completeness_manifest.json");

    private PrepareBuild() {}

    static Path prepare(Path inputBuild, Path workRoot) throws Exception {
        Path source = inputBuild.toAbsolutePath().normalize();
        Path manifest = source.resolve("source_manifest.json");
        require(Files.isRegularFile(manifest), "Missing source_manifest.json in " + source);

        JsonNode root = new ObjectMapper().readTree(manifest.toFile());
        String buildId = root.path("buildId").asText("");
        require(!buildId.isBlank(), "source_manifest.json has no buildId");
        require(buildId.equals(source.getFileName().toString()),
                "Build folder name '" + source.getFileName() + "' differs from buildId '" + buildId + "'");
        require(Files.isDirectory(source.resolve("Enriched")), "Missing Enriched folder in " + source);
        require(Files.isRegularFile(source.resolve("validation/completeness_manifest.json")),
                "Missing validation/completeness_manifest.json in " + source);

        Path target = workRoot.toAbsolutePath().normalize().resolve("staging").resolve(buildId);
        require(!Files.exists(target), "Work build already exists: " + target);
        Files.createDirectories(target);
        try {
            for (String name : MANIFEST_FILES) {
                Path file = source.resolve(name);
                if (Files.isRegularFile(file)) Files.copy(file, target.resolve(name));
            }
            copyTree(source.resolve("validation"), target.resolve("validation"), false);
            copyTree(source.resolve("source_snapshot"), target.resolve("source_snapshot"), false);
            copyTree(source.resolve("Enriched"), target.resolve("Enriched"), true);
            for (String name : HASHED_FILES) {
                require(sha256(source.resolve(name)).equals(sha256(target.resolve(name))),
                        "Copied file differs from the input build: " + name);
            }
        } catch (Exception e) {
            deleteTree(target);
            throw e;
        }
        return target;
    }

    private static void copyTree(Path from, Path to, boolean link) throws IOException {
        if (!Files.isDirectory(from)) return;
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path path : (Iterable<Path>) walk.sorted()::iterator) {
                Path destination = to.resolve(from.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else if (link) {
                    Files.createDirectories(destination.getParent());
                    try {
                        Files.createLink(destination, path);
                    } catch (IOException | UnsupportedOperationException e) {
                        Files.copy(path, destination);
                    }
                } else {
                    Files.createDirectories(destination.getParent());
                    Files.copy(path, destination);
                }
            }
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path path : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(path);
            }
        }
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) digest.update(buffer, 0, read);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format("%02x", b));
        return hex.toString();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}
