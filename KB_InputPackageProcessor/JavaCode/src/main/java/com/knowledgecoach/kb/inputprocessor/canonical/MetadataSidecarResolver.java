package com.knowledgecoach.kb.inputprocessor.canonical;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Purpose: finds the .metadata.properties.xml sidecar of an HTML file.
 * Place: used by the HTML extractor, the enricher and the audit; the sidecar normally sits beside the HTML.
 * Contract: falls back to a sibling Metadata folder under an ancestor named Html; else returns the sibling path.
 * Verification: PipelineSmokeTest.
 */
public final class MetadataSidecarResolver {

    private MetadataSidecarResolver() {}

    /** Real sidecar path if found by either convention, else the primary (sibling) path — caller
     *  still does its own {@code Files.exists()} check and no-ops if that's absent too. */
    public static Path resolve(File htmlFile) {
        Path sibling = htmlFile.toPath().resolveSibling(htmlFile.getName() + ".metadata.properties.xml");
        if (Files.exists(sibling)) return sibling;

        Path fallback = resolveViaHtmlMetadataSplit(htmlFile);
        if (fallback != null && Files.exists(fallback)) return fallback;

        return sibling;
    }

    private static Path resolveViaHtmlMetadataSplit(File htmlFile) {
        Path cursor = htmlFile.toPath().toAbsolutePath().getParent();
        Path htmlRoot = null;
        while (cursor != null) {
            Path name = cursor.getFileName();
            if (name != null && "Html".equals(name.toString())) {
                htmlRoot = cursor;
                break;
            }
            cursor = cursor.getParent();
        }
        if (htmlRoot == null || htmlRoot.getParent() == null) return null;

        Path relative = htmlRoot.relativize(htmlFile.toPath().toAbsolutePath());
        Path metadataRoot = htmlRoot.getParent().resolve("Metadata");
        return metadataRoot.resolve(relative.toString() + ".metadata.properties.xml");
    }
}
