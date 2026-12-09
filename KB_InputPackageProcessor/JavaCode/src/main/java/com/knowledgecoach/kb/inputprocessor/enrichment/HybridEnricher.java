package com.knowledgecoach.kb.inputprocessor.enrichment;

import com.fasterxml.jackson.databind.JsonNode;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;

import com.knowledgecoach.kb.inputprocessor.canonical.CanonicalModelSerializer;
import com.knowledgecoach.kb.inputprocessor.canonical.DocxExtractor;
import com.knowledgecoach.kb.inputprocessor.canonical.HtmlCanonicalEnricher;
import com.knowledgecoach.kb.inputprocessor.canonical.HtmlCanonicalExtractor;
import com.knowledgecoach.kb.inputprocessor.canonical.RuleCatalogMatcher;
import com.knowledgecoach.kb.inputprocessor.common.DocumentCode;
import com.knowledgecoach.kb.inputprocessor.common.Files2;
import com.knowledgecoach.kb.inputprocessor.common.Hashing;
import com.knowledgecoach.kb.inputprocessor.inventory.SourceInventory;
import com.knowledgecoach.kb.inputprocessor.model.CanonicalDocument;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Step 1: per-document hybrid enrichment.
 *
 * <p>A document with both Word and annotated HTML follows the Word-to-canonical plus
 * HTML-enrichment path. An annotated HTML document without a Word twin follows the HTML-only
 * path. Word-only documents are recorded as skipped because they carry no human rule labels.
 * The corpus is built in {@code Enriched.building} and published as {@code Enriched} only after
 * every document succeeds and its complete {@code script#rules} array is proven identical in the
 * serialized output.</p>
 */
public final class HybridEnricher {

    public static final String MANIFEST_FILE = "enrichment_manifest.json";
    public static final String REPORT_FILE = "enrichment_report.md";
    public static final String STATUS_COMPLETE = "ENRICHMENT_COMPLETE";
    public static final String STATUS_FAILED = "ENRICHMENT_FAILED";

    private HybridEnricher() {}

    /**
     * Enriches every annotated document listed in the source manifest into
     * {@code <stagingRoot>/Enriched/<Title>/<FAMILY>/<CODE>_enriched.json}.
     */
    public static EnrichmentManifest enrich(SourceInventory.Manifest source, Path sourceManifestPath) throws Exception {
        if (!SourceInventory.STATUS_COMPLETE.equals(source.status)
                || source.blockingIssues == null || !source.blockingIssues.isEmpty()) {
            throw new IllegalStateException("Source inventory is not publishable: " + source.status);
        }

        Path stagingRoot = Path.of(source.stagingRoot).toAbsolutePath().normalize();
        Path buildingRoot = stagingRoot.resolve("Enriched.building");
        Path finalRoot = stagingRoot.resolve("Enriched");
        Path manifestPath = stagingRoot.resolve(MANIFEST_FILE);
        Path reportPath = stagingRoot.resolve(REPORT_FILE);
        Files2.refuseExisting(buildingRoot, "An unfinished enrichment directory already exists");
        Files2.refuseExisting(finalRoot, "The immutable enriched corpus already exists");
        Files2.refuseExisting(manifestPath, "The enrichment manifest already exists");
        Files2.refuseExisting(reportPath, "The enrichment report already exists");

        EnrichmentManifest result = new EnrichmentManifest();
        result.buildId = source.buildId;
        result.sourceManifest = sourceManifestPath.toAbsolutePath().normalize().toString();
        result.sourceManifestSha256 = Hashing.sha256(sourceManifestPath);
        result.startedAt = Instant.now().toString();
        result.status = "ENRICHMENT_RUNNING";
        result.expectedDocuments = source.totals.htmlFiles;
        result.expectedGroundTruthRules = source.totals.groundTruthRuleInstances;
        result.skippedWordOnlyDocuments = source.totals.wordOnlyDocuments;

        Files.createDirectories(buildingRoot);
        RuleCatalogMatcher matcher = new RuleCatalogMatcher();

        for (SourceInventory.PackageEntry pkg : source.packages) {
            for (SourceInventory.DocumentEntry sourceDoc : pkg.documents) {
                if ("WORD_ONLY_NO_GROUND_TRUTH".equals(sourceDoc.pairingStatus)) {
                    DocumentResult skipped = new DocumentResult();
                    skipped.title = pkg.title;
                    skipped.documentCode = sourceDoc.documentCode;
                    skipped.mode = "WORD_ONLY_NO_GROUND_TRUTH";
                    skipped.status = "SKIPPED";
                    skipped.message = "No annotated HTML and therefore no human rule labels";
                    result.documents.add(skipped);
                    continue;
                }

                DocumentResult documentResult = enrichOne(pkg.title, sourceDoc, matcher, buildingRoot);
                result.documents.add(documentResult);
                if ("OK".equals(documentResult.status)) {
                    result.enrichedDocuments++;
                    result.actualGroundTruthRules += documentResult.actualGroundTruthRules;
                    result.totalWarnings += documentResult.warnings;
                    if ("PAIRED_WORD_HTML".equals(documentResult.mode)) result.pairedDocuments++;
                    if ("HTML_ONLY".equals(documentResult.mode)) result.htmlOnlyDocuments++;
                } else {
                    result.failedDocuments++;
                }
            }
        }

        result.validationErrors.addAll(validateTotals(source, result));
        if (result.failedDocuments == 0 && result.validationErrors.isEmpty()) {
            Files2.moveAtomically(buildingRoot, finalRoot);
            result.status = STATUS_COMPLETE;
        } else {
            result.status = STATUS_FAILED;
        }
        result.completedAt = Instant.now().toString();

        write(result, stagingRoot);
        return result;
    }

    /** Writes enrichment_manifest.json and enrichment_report.md into the staging root. */
    public static void write(EnrichmentManifest result, Path stagingRoot) throws IOException {
        Files2.writeJsonAtomically(stagingRoot.resolve(MANIFEST_FILE), result);
        Files.writeString(stagingRoot.resolve(REPORT_FILE), renderReport(result), StandardCharsets.UTF_8);
    }

    public static EnrichmentManifest read(Path manifestPath) throws IOException {
        return Files2.MAPPER.readValue(manifestPath.toFile(), EnrichmentManifest.class);
    }

    private static DocumentResult enrichOne(String title, SourceInventory.DocumentEntry sourceDoc,
                                            RuleCatalogMatcher matcher, Path buildingRoot) {
        DocumentResult out = new DocumentResult();
        out.title = title;
        out.documentCode = sourceDoc.documentCode;
        out.expectedGroundTruthRules = sourceDoc.groundTruthRuleCount;
        out.startedAt = Instant.now().toString();
        long started = System.nanoTime();

        try {
            if (sourceDoc.htmlArtifacts.size() != 1) {
                throw new IllegalStateException("Expected exactly one HTML artifact, found "
                        + sourceDoc.htmlArtifacts.size());
            }
            SourceInventory.Artifact htmlArtifact = sourceDoc.htmlArtifacts.get(0);
            Path html = verifyArtifact(htmlArtifact);
            out.htmlSource = html.toString();
            out.htmlSourceSha256 = htmlArtifact.sha256;
            JsonNode sourceRules = readRules(html);
            if (sourceRules.size() != sourceDoc.groundTruthRuleCount) {
                throw new IllegalStateException("Manifest/source rules count mismatch: manifest="
                        + sourceDoc.groundTruthRuleCount + ", source=" + sourceRules.size());
            }

            CanonicalDocument canonical;
            if ("PAIRED".equals(sourceDoc.pairingStatus)) {
                if (sourceDoc.wordArtifacts.size() != 1) {
                    throw new IllegalStateException("Expected exactly one Word artifact, found "
                            + sourceDoc.wordArtifacts.size());
                }
                SourceInventory.Artifact wordArtifact = sourceDoc.wordArtifacts.get(0);
                Path word = verifyArtifact(wordArtifact);
                out.wordSource = word.toString();
                out.wordSourceSha256 = wordArtifact.sha256;
                out.mode = "PAIRED_WORD_HTML";
                canonical = new DocxExtractor().extract(word.toFile());
                matcher.enrichComments(canonical);
            } else if ("HTML_ONLY_GROUND_TRUTH".equals(sourceDoc.pairingStatus)) {
                out.mode = "HTML_ONLY";
                canonical = new HtmlCanonicalExtractor().extract(html.toFile());
            } else {
                throw new IllegalStateException("Unsupported pairing status: " + sourceDoc.pairingStatus);
            }

            HtmlCanonicalEnricher.EnrichmentResult enrichment =
                    new HtmlCanonicalEnricher().enrich(canonical, html.toFile());
            JsonNode inMemoryRules = Files2.MAPPER.valueToTree(canonical.getGroundTruthRules());
            if (!sourceRules.equals(inMemoryRules)) {
                throw new IllegalStateException("Ground-truth rules changed during extraction/enrichment");
            }
            if (enrichment.groundTruthRulesFound != sourceRules.size()) {
                throw new IllegalStateException("Enricher/source rule count mismatch: enricher="
                        + enrichment.groundTruthRulesFound + ", source=" + sourceRules.size());
            }

            Path output = buildingRoot.resolve(title).resolve(DocumentCode.family(sourceDoc.documentCode))
                    .resolve(sourceDoc.documentCode + "_enriched.json");
            Files.createDirectories(output.getParent());
            Path temporary = output.resolveSibling(output.getFileName() + ".tmp");
            CanonicalModelSerializer.writeJson(canonical, temporary.toFile());

            JsonNode serializedRules = Files2.MAPPER.readTree(temporary.toFile()).path("ground_truth_rules");
            if (!sourceRules.equals(serializedRules)) {
                Files.deleteIfExists(temporary);
                throw new IllegalStateException("Serialized ground-truth rules are not identical to source HTML");
            }
            Files2.moveAtomically(temporary, output);

            out.outputRelativePath = buildingRoot.relativize(output).toString().replace('\\', '/');
            out.outputSha256 = Hashing.sha256(output);
            out.outputBytes = Files.size(output);
            out.actualGroundTruthRules = canonical.getGroundTruthRules().size();
            out.semanticRulesMatch = true;
            out.objects = canonical.getObjects().size();
            out.comments = canonical.getComments().size();
            out.relationships = canonical.getRelationships().size();
            out.htmlObjects = canonical.getHtmlObjects().size();
            out.tablesMatched = enrichment.tablesMatched;
            out.rowsEnriched = enrichment.rowsEnriched;
            out.cellsEnriched = enrichment.cellsEnriched;
            out.inputControls = enrichment.inputControlsFound;
            out.sectionParts = enrichment.sectionPartsFound;
            out.crossReferences = enrichment.crossReferencesFound;
            out.numLevelElements = enrichment.numLevelElementsFound;
            out.warnings = enrichment.warnings;
            out.warningMessages.addAll(enrichment.warningMessages);
            out.status = "OK";
        } catch (Exception e) {
            out.status = "ERROR";
            out.exceptionType = e.getClass().getName();
            out.message = e.getMessage();
        } finally {
            out.completedAt = Instant.now().toString();
            out.elapsedMillis = (System.nanoTime() - started) / 1_000_000L;
        }
        return out;
    }

    private static Path verifyArtifact(SourceInventory.Artifact artifact) throws Exception {
        Path file = Path.of(artifact.absolutePath).toAbsolutePath().normalize();
        if (!Files.isRegularFile(file)) throw new IllegalStateException("Source artifact is missing: " + file);
        if (!Hashing.sha256(file).equalsIgnoreCase(artifact.sha256)) {
            throw new IllegalStateException("Source artifact changed after inventory: " + file);
        }
        return file;
    }

    private static JsonNode readRules(Path html) throws Exception {
        org.jsoup.nodes.Document parsed = Jsoup.parse(html.toFile(), StandardCharsets.UTF_8.name());
        Element script = parsed.selectFirst("script#rules");
        if (script == null) throw new IllegalStateException("Annotated HTML has no script#rules: " + html);
        JsonNode rules = Files2.MAPPER.readTree(script.data().trim());
        if (rules == null || !rules.isArray()) {
            throw new IllegalStateException("script#rules is not a JSON array: " + html);
        }
        return rules;
    }

    private static List<String> validateTotals(SourceInventory.Manifest source, EnrichmentManifest result) {
        List<String> errors = new ArrayList<>();
        if (result.enrichedDocuments != source.totals.htmlFiles) {
            errors.add("Expected " + source.totals.htmlFiles + " enriched documents but produced "
                    + result.enrichedDocuments);
        }
        if (result.pairedDocuments != source.totals.pairedDocuments) {
            errors.add("Expected " + source.totals.pairedDocuments + " paired documents but produced "
                    + result.pairedDocuments);
        }
        if (result.htmlOnlyDocuments != source.totals.htmlOnlyGroundTruthDocuments) {
            errors.add("Expected " + source.totals.htmlOnlyGroundTruthDocuments
                    + " HTML-only documents but produced " + result.htmlOnlyDocuments);
        }
        if (result.actualGroundTruthRules != source.totals.groundTruthRuleInstances) {
            errors.add("Expected " + source.totals.groundTruthRuleInstances
                    + " ground-truth rules but preserved " + result.actualGroundTruthRules);
        }
        return errors;
    }

    public static String renderReport(EnrichmentManifest result) {
        StringBuilder out = new StringBuilder();
        out.append("# Hybrid Corpus Enrichment\n\n")
                .append("- Build ID: `").append(result.buildId).append("`\n")
                .append("- Status: **").append(result.status).append("**\n")
                .append("- Enriched documents: **").append(result.enrichedDocuments)
                .append(" / ").append(result.expectedDocuments).append("**\n")
                .append("- Paired Word + HTML: **").append(result.pairedDocuments).append("**\n")
                .append("- HTML-only: **").append(result.htmlOnlyDocuments).append("**\n")
                .append("- Word-only skipped: **").append(result.skippedWordOnlyDocuments).append("**\n")
                .append("- Human rule instances preserved: **")
                .append(result.actualGroundTruthRules).append(" / ")
                .append(result.expectedGroundTruthRules).append("**\n")
                .append("- Enrichment warnings retained: **").append(result.totalWarnings).append("**\n")
                .append("- Failed documents: **").append(result.failedDocuments).append("**\n\n");
        if (!result.validationErrors.isEmpty()) {
            out.append("## Validation failures\n\n");
            for (String error : result.validationErrors) out.append("- ").append(error).append('\n');
            out.append('\n');
        }
        out.append("## Documents\n\n")
                .append("| Title | Document | Mode | Status | GT rules | Objects | Controls | Warnings | ms |\n")
                .append("|---|---|---|---|---:|---:|---:|---:|---:|\n");
        for (DocumentResult doc : result.documents) {
            out.append('|').append(doc.title)
                    .append('|').append(doc.documentCode)
                    .append('|').append(doc.mode)
                    .append('|').append(doc.status)
                    .append('|').append(doc.actualGroundTruthRules)
                    .append('|').append(doc.objects)
                    .append('|').append(doc.inputControls)
                    .append('|').append(doc.warnings)
                    .append('|').append(doc.elapsedMillis).append("|\n");
        }
        return out.toString();
    }

    public static final class EnrichmentManifest {
        public String buildId;
        public String sourceManifest;
        public String sourceManifestSha256;
        public String startedAt;
        public String completedAt;
        public String status;
        public int expectedDocuments;
        public int enrichedDocuments;
        public int pairedDocuments;
        public int htmlOnlyDocuments;
        public int skippedWordOnlyDocuments;
        public int failedDocuments;
        public int expectedGroundTruthRules;
        public int actualGroundTruthRules;
        public int totalWarnings;
        public List<String> validationErrors = new ArrayList<>();
        public List<DocumentResult> documents = new ArrayList<>();
    }

    public static final class DocumentResult {
        public String title;
        public String documentCode;
        public String mode;
        public String status;
        public String startedAt;
        public String completedAt;
        public long elapsedMillis;
        public String wordSource;
        public String wordSourceSha256;
        public String htmlSource;
        public String htmlSourceSha256;
        public String outputRelativePath;
        public String outputSha256;
        public long outputBytes;
        public int expectedGroundTruthRules;
        public int actualGroundTruthRules;
        public boolean semanticRulesMatch;
        public int objects;
        public int comments;
        public int relationships;
        public int htmlObjects;
        public int tablesMatched;
        public int rowsEnriched;
        public int cellsEnriched;
        public int inputControls;
        public int sectionParts;
        public int crossReferences;
        public int numLevelElements;
        public int warnings;
        public List<String> warningMessages = new ArrayList<>();
        public String exceptionType;
        public String message;
    }
}
