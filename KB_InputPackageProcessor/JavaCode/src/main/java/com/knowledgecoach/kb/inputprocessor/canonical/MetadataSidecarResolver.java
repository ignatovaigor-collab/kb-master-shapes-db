package com.knowledgecoach.kb.inputprocessor.canonical;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Resolves a document's {@code .metadata.properties.xml} sidecar path (EXPLAINED.md §3), with a
 * fallback for packages that keep metadata in a separate sibling folder instead of co-located
 * next to each HTML file (e.g. an assembled {@code Html/}+{@code Metadata/} input package).
 *
 * <p><b>Primary convention (preferred, matches the real Commercial Title/KC export shape):</b>
 * the sidecar sits right next to its HTML file, named {@code <file>.html.metadata.properties.xml}.
 *
 * <p><b>Fallback (only tried when the primary lookup finds nothing):</b> if any ancestor
 * directory of the HTML file is literally named {@code Html}, mirror the HTML file's path
 * relative to that ancestor under a sibling {@code Metadata} folder at the same level — e.g.
 * {@code .../Html/AID/AID-201.html} → {@code .../Metadata/AID/AID-201.html.metadata.properties.xml}.
 * This exists because splitting metadata into its own folder (done once for
 * {@code INPUT_PACKAGE_CommercialTitle_Audit}, a human-browsable artifact inventory) would otherwise
 * silently enrich zero metadata — the same sibling-only lookup gap first found in the Real Estate
 * Compilations test package's {@code documents/} mirror tree.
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
