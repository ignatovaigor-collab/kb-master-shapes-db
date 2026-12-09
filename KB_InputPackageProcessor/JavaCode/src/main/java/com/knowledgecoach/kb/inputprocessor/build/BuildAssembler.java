package com.knowledgecoach.kb.inputprocessor.build;

import com.knowledgecoach.kb.inputprocessor.app.Layout;
import com.knowledgecoach.kb.inputprocessor.audit.CompletenessAuditor;
import com.knowledgecoach.kb.inputprocessor.common.Files2;
import com.knowledgecoach.kb.inputprocessor.common.Hashing;
import com.knowledgecoach.kb.inputprocessor.enrichment.HybridEnricher;
import com.knowledgecoach.kb.inputprocessor.inventory.SourceInventory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Combines the per-package outputs into one build under {@code KB_OutputResults/staging/<buildId>}
 * and runs the corpus-level completeness audit. The enriched files are hard-linked, not copied,
 * so the build costs no extra disk space. The result has the layout the reference importer reads:
 * source_manifest.json, enrichment_manifest.json, Enriched/, source_snapshot/, validation/.
 */
public final class BuildAssembler {

    private BuildAssembler() {}

    public static CompletenessAuditor.AuditManifest assemble(
            Layout layout, List<Layout.PackageRef> packages, String buildId) throws Exception {
        if (packages.isEmpty()) throw new IllegalArgumentException("No packages to assemble");
        Path staging = layout.buildRoot(buildId).toAbsolutePath().normalize();
        Files2.refuseExisting(staging, "Build already exists; build ids are immutable");

        SourceInventory.Manifest merged = new SourceInventory.Manifest();
        merged.buildId = buildId;
        merged.createdAt = Instant.now().toString();
        merged.artifactRoot = layout.outputRoot().toAbsolutePath().normalize().toString();
        merged.stagingRoot = staging.toString();

        HybridEnricher.EnrichmentManifest enrichment = new HybridEnricher.EnrichmentManifest();
        enrichment.buildId = buildId;
        enrichment.startedAt = Instant.now().toString();

        Set<String> titles = new HashSet<>();
        for (Layout.PackageRef pkg : packages) {
            Path source = pkg.outputDir().resolve(SourceInventory.MANIFEST_FILE);
            Path enriched = pkg.outputDir().resolve(HybridEnricher.MANIFEST_FILE);
            if (!Files.isRegularFile(source) || !Files.isRegularFile(enriched)) {
                throw new IllegalStateException("Package '" + pkg.name() + "' has not been processed: " + pkg.outputDir());
            }
            SourceInventory.Manifest packageSource = SourceInventory.read(source);
            HybridEnricher.EnrichmentManifest packageEnrichment = HybridEnricher.read(enriched);
            if (!SourceInventory.STATUS_COMPLETE.equals(packageSource.status)
                    || !HybridEnricher.STATUS_COMPLETE.equals(packageEnrichment.status)) {
                throw new IllegalStateException("Package '" + pkg.name() + "' did not complete steps 0 and 1");
            }
            for (SourceInventory.PackageEntry entry : packageSource.packages) {
                if (!titles.add(entry.title)) throw new IllegalStateException("Duplicate title: " + entry.title);
                merged.packages.add(entry);
            }
            enrichment.enrichedDocuments += packageEnrichment.enrichedDocuments;
            enrichment.pairedDocuments += packageEnrichment.pairedDocuments;
            enrichment.htmlOnlyDocuments += packageEnrichment.htmlOnlyDocuments;
            enrichment.skippedWordOnlyDocuments += packageEnrichment.skippedWordOnlyDocuments;
            enrichment.actualGroundTruthRules += packageEnrichment.actualGroundTruthRules;
            enrichment.totalWarnings += packageEnrichment.totalWarnings;
            enrichment.documents.addAll(packageEnrichment.documents);
        }

        SourceInventory.finish(merged);
        if (!SourceInventory.STATUS_COMPLETE.equals(merged.status)) {
            throw new IllegalStateException("Merged source inventory has blocking issues: " + merged.blockingIssues);
        }

        Files.createDirectories(staging);
        Path sourceManifest = SourceInventory.write(merged);
        for (Layout.PackageRef pkg : packages) linkEnriched(pkg.outputDir().resolve("Enriched"), staging.resolve("Enriched"));

        enrichment.sourceManifest = sourceManifest.toString();
        enrichment.sourceManifestSha256 = Hashing.sha256(sourceManifest);
        enrichment.expectedDocuments = merged.totals.htmlFiles;
        enrichment.expectedGroundTruthRules = merged.totals.groundTruthRuleInstances;
        enrichment.failedDocuments = 0;
        enrichment.completedAt = Instant.now().toString();
        if (enrichment.enrichedDocuments != merged.totals.htmlFiles
                || enrichment.actualGroundTruthRules != merged.totals.groundTruthRuleInstances) {
            enrichment.validationErrors.add("Merged enrichment counts differ from the merged source manifest");
        }
        enrichment.status = enrichment.validationErrors.isEmpty()
                ? HybridEnricher.STATUS_COMPLETE : HybridEnricher.STATUS_FAILED;
        HybridEnricher.write(enrichment, staging);
        if (!HybridEnricher.STATUS_COMPLETE.equals(enrichment.status)) {
            throw new IllegalStateException(String.join("; ", enrichment.validationErrors));
        }

        return CompletenessAuditor.audit(sourceManifest);
    }

    private static void linkEnriched(Path from, Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                Files2.linkOrCopy(file, to.resolve(from.relativize(file)));
            }
        }
    }
}
