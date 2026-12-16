package com.knowledgecoach.kb.inputprocessor.app;

import com.knowledgecoach.kb.inputprocessor.common.Files2;
import com.knowledgecoach.kb.inputprocessor.enrichment.HybridEnricher;
import com.knowledgecoach.kb.inputprocessor.inventory.SourceInventory;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** Runs steps 0 (inventory) and 1 (enrichment) for one input package into its output folder. */
public final class PackageProcessor {

    public enum Status { DONE, SKIPPED, FAILED }

    public record Result(String name, Status status, String message) {}

    private PackageProcessor() {}

    public static Result process(Layout layout, Layout.PackageRef pkg, Path ruleCatalog, boolean force, boolean verbose) {
        PrintStream console = System.out;
        if (!verbose) System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        try {
            return processQuietly(layout, pkg, ruleCatalog, force);
        } finally {
            System.setOut(console);
        }
    }

    private static Result processQuietly(Layout layout, Layout.PackageRef pkg, Path ruleCatalog, boolean force) {
        try {
            Path output = pkg.outputDir();
            if (Files.exists(output)) {
                if (force) {
                    Files2.deleteTreeInside(layout.outputRoot(), output);
                } else if (isComplete(output)) {
                    return new Result(pkg.name(), Status.SKIPPED, "already processed (use --force to redo)");
                } else {
                    return new Result(pkg.name(), Status.FAILED,
                            "an incomplete output exists at " + output + " (use --force to redo)");
                }
            }

            Map<String, Path> sources = new LinkedHashMap<>();
            sources.put(pkg.title(), pkg.inputDir());
            SourceInventory.Manifest source = SourceInventory.scan(
                    "package-" + pkg.name(), layout.outputRoot(), output, sources);
            Path sourceManifest = SourceInventory.write(source);
            if (!SourceInventory.STATUS_COMPLETE.equals(source.status)) {
                return new Result(pkg.name(), Status.FAILED,
                        source.blockingIssues.size() + " blocking inventory issue(s); see " + sourceManifest);
            }

            HybridEnricher.EnrichmentManifest enrichment = HybridEnricher.enrich(source, sourceManifest, ruleCatalog);
            if (!HybridEnricher.STATUS_COMPLETE.equals(enrichment.status)) {
                return new Result(pkg.name(), Status.FAILED, enrichment.failedDocuments
                        + " failed document(s); see " + output.resolve(HybridEnricher.MANIFEST_FILE));
            }
            return new Result(pkg.name(), Status.DONE, enrichment.enrichedDocuments + " documents ("
                    + enrichment.pairedDocuments + " paired, " + enrichment.htmlOnlyDocuments + " HTML-only, "
                    + enrichment.skippedWordOnlyDocuments + " Word-only skipped), "
                    + enrichment.actualGroundTruthRules + " rules");
        } catch (Exception e) {
            return new Result(pkg.name(), Status.FAILED, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** A package output is complete when both of its manifests report success. */
    public static boolean isComplete(Path output) {
        try {
            Path source = output.resolve(SourceInventory.MANIFEST_FILE);
            Path enrichment = output.resolve(HybridEnricher.MANIFEST_FILE);
            return Files.isRegularFile(source) && Files.isRegularFile(enrichment)
                    && SourceInventory.STATUS_COMPLETE.equals(SourceInventory.read(source).status)
                    && HybridEnricher.STATUS_COMPLETE.equals(HybridEnricher.read(enrichment).status);
        } catch (Exception e) {
            return false;
        }
    }
}
