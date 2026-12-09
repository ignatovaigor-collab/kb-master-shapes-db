package com.knowledgecoach.kb.inputprocessor.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The on-disk contract of the processor: {@code KB_InputPackages/<name>_input} packages are read and
 * {@code KB_OutputResults/<name>_output} folders are written; builds live in
 * {@code KB_OutputResults/staging/<buildId>}.
 */
public record Layout(Path root) {

    public static final String INPUT_SUFFIX = "_input";
    public static final String OUTPUT_SUFFIX = "_output";

    public Path inputRoot() {
        return root.resolve("KB_InputPackages");
    }

    public Path outputRoot() {
        return root.resolve("KB_OutputResults");
    }

    public Path buildRoot(String buildId) {
        return outputRoot().resolve("staging").resolve(buildId);
    }

    /** A root is usable if it contains the KB_InputPackages folder. */
    public static boolean isRoot(Path candidate) {
        return Files.isDirectory(candidate.resolve("KB_InputPackages"));
    }

    /** All {@code *_input} packages, sorted by name, optionally restricted to the given names. */
    public List<PackageRef> discover(Set<String> only) throws IOException {
        List<PackageRef> packages = new ArrayList<>();
        Set<String> titles = new HashSet<>();
        if (!Files.isDirectory(inputRoot())) {
            throw new IOException("Missing input folder: " + inputRoot());
        }
        try (Stream<Path> children = Files.list(inputRoot())) {
            for (Path dir : children.filter(Files::isDirectory).sorted().toList()) {
                String folder = dir.getFileName().toString();
                if (!folder.endsWith(INPUT_SUFFIX)) {
                    System.out.println("[skip] " + folder + " does not end with " + INPUT_SUFFIX);
                    continue;
                }
                String name = folder.substring(0, folder.length() - INPUT_SUFFIX.length());
                if (!only.isEmpty() && !only.contains(name)) continue;
                PackageRef ref = new PackageRef(name, titleOf(name), dir, outputRoot().resolve(name + OUTPUT_SUFFIX));
                if (!titles.add(ref.title())) {
                    throw new IllegalStateException("Two packages map to the title '" + ref.title() + "'");
                }
                packages.add(ref);
            }
        }
        for (String wanted : only) {
            if (packages.stream().noneMatch(p -> p.name().equals(wanted))) {
                throw new IllegalArgumentException("No input package named '" + wanted + "' under " + inputRoot());
            }
        }
        return packages;
    }

    /** CommercialTitle_Audit and INPUT_PACKAGE_CommercialTitle_Audit both become the title "Audit". */
    public static String titleOf(String packageName) {
        String title = packageName;
        if (title.toUpperCase(Locale.ROOT).startsWith("INPUT_PACKAGE_")) title = title.substring("INPUT_PACKAGE_".length());
        if (title.toLowerCase(Locale.ROOT).startsWith("commercialtitle_")) title = title.substring("commercialtitle_".length());
        return title.isEmpty() ? packageName : title;
    }

    /** One input package and where its results go. */
    public record PackageRef(String name, String title, Path inputDir, Path outputDir) {}
}
