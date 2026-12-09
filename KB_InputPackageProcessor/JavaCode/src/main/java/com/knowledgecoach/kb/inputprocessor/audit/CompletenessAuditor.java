package com.knowledgecoach.kb.inputprocessor.audit;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import org.jsoup.Jsoup;
import org.jsoup.nodes.DataNode;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;

import com.knowledgecoach.kb.inputprocessor.canonical.MetadataSidecarResolver;
import com.knowledgecoach.kb.inputprocessor.common.Files2;
import com.knowledgecoach.kb.inputprocessor.common.Hashing;
import com.knowledgecoach.kb.inputprocessor.enrichment.HybridEnricher;
import com.knowledgecoach.kb.inputprocessor.inventory.SourceInventory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Step 2: completeness gate over the whole enriched corpus.
 *
 * <p>Copies all metadata and entity/risk artifacts into {@code source_snapshot/}, verifies their
 * hashes, proves that each enriched HTML-node snapshot exactly represents the source DOM,
 * validates document metadata and canonical parents, and resolves every rule
 * {@code providedValue.objectId} against the corpus-wide CMS identity index. References outside
 * the corpus are written to an explicit ledger instead of being discarded. The audit is
 * corpus-level because rules in one package can reference forms in another.</p>
 */
public final class CompletenessAuditor {

    public static final String STATUS_PASSED = "COMPLETENESS_GATE_PASSED";
    public static final String STATUS_FAILED = "COMPLETENESS_GATE_FAILED";

    private static final Pattern UUID = Pattern.compile(
            "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private CompletenessAuditor() {}

    /** Audits the staged build that owns the given source manifest and writes its snapshot and validation folders. */
    public static AuditManifest audit(Path sourceManifestPath) throws Exception {
        sourceManifestPath = sourceManifestPath.toAbsolutePath().normalize();
        SourceInventory.Manifest source = SourceInventory.read(sourceManifestPath);
        require(SourceInventory.STATUS_COMPLETE.equals(source.status),
                "Source inventory is not complete: " + source.status);

        Path stagingRoot = Path.of(source.stagingRoot).toAbsolutePath().normalize();
        Path enrichedRoot = stagingRoot.resolve("Enriched");
        Path enrichmentManifestPath = stagingRoot.resolve(HybridEnricher.MANIFEST_FILE);
        require(Files.isDirectory(enrichedRoot), "Missing enriched corpus: " + enrichedRoot);
        require(Files.isRegularFile(enrichmentManifestPath),
                "Missing enrichment manifest: " + enrichmentManifestPath);
        HybridEnricher.EnrichmentManifest enrichment = HybridEnricher.read(enrichmentManifestPath);
        require(HybridEnricher.STATUS_COMPLETE.equals(enrichment.status),
                "Enrichment is not complete: " + enrichment.status);

        Path workRoot = stagingRoot.resolve("completeness.building");
        Path sourceSnapshotWork = workRoot.resolve("source_snapshot");
        Path validationWork = workRoot.resolve("validation");
        Path sourceSnapshotFinal = stagingRoot.resolve("source_snapshot");
        Path validationFinal = stagingRoot.resolve("validation");
        Files2.refuseExisting(workRoot, "Immutable output already exists");
        Files2.refuseExisting(sourceSnapshotFinal, "Immutable output already exists");
        Files2.refuseExisting(validationFinal, "Immutable output already exists");
        Files.createDirectories(sourceSnapshotWork);
        Files.createDirectories(validationWork);

        AuditManifest audit = new AuditManifest();
        audit.buildId = source.buildId;
        audit.startedAt = Instant.now().toString();
        audit.sourceManifestSha256 = Hashing.sha256(sourceManifestPath);
        audit.enrichmentManifestSha256 = Hashing.sha256(enrichmentManifestPath);
        audit.expectedDocuments = source.totals.htmlFiles;
        audit.expectedGroundTruthRules = source.totals.groundTruthRuleInstances;

        try {
            snapshotAuxiliaryArtifacts(source, sourceSnapshotWork, audit);
            Map<String, HybridEnricher.DocumentResult> enrichmentByDocument = indexEnrichmentManifest(enrichment);
            List<DocumentContext> contexts = inspectDocuments(source, enrichedRoot, enrichmentByDocument, audit);
            resolveRuleReferences(contexts, audit);
            validateAggregateGate(source, enrichment, audit);

            audit.status = audit.errors.isEmpty() ? STATUS_PASSED : STATUS_FAILED;
            audit.completedAt = Instant.now().toString();
            writeJson(validationWork.resolve("completeness_manifest.json"), audit);
            writeJson(validationWork.resolve("unresolved_references.json"), audit.unresolvedReferences);
            writeJson(sourceSnapshotWork.resolve("metadata_catalog.json"), audit.metadataArtifacts);
            writeJson(sourceSnapshotWork.resolve("entity_and_risk_catalog.json"), audit.entityArtifacts);
            Files.writeString(validationWork.resolve("completeness_report.md"),
                    renderReport(audit), StandardCharsets.UTF_8);

            if (!audit.errors.isEmpty()) {
                throw new IllegalStateException("Completeness gate found " + audit.errors.size()
                        + " blocking error(s); inspect " + validationWork);
            }

            Files2.moveAtomically(sourceSnapshotWork, sourceSnapshotFinal);
            Files2.moveAtomically(validationWork, validationFinal);
            Files.delete(workRoot);
            return audit;
        } catch (Exception e) {
            if (audit.completedAt == null) audit.completedAt = Instant.now().toString();
            if (audit.status == null) audit.status = STATUS_FAILED;
            if (audit.errors.isEmpty()) audit.errors.add(e.getClass().getName() + ": " + e.getMessage());
            Files.createDirectories(validationWork);
            writeJson(validationWork.resolve("completeness_manifest.json"), audit);
            Files.writeString(validationWork.resolve("completeness_report.md"),
                    renderReport(audit), StandardCharsets.UTF_8);
            throw e;
        }
    }

    private static void snapshotAuxiliaryArtifacts(
            SourceInventory.Manifest source, Path snapshotRoot, AuditManifest audit) throws Exception {
        for (SourceInventory.PackageEntry pkg : source.packages) {
            for (SourceInventory.Artifact artifact : pkg.artifacts) {
                if (!"METADATA".equals(artifact.artifactType)
                        && !"ENTITY_LIST".equals(artifact.artifactType)) continue;

                Path original = verifyArtifact(artifact);
                Path destination = snapshotRoot.resolve(pkg.title)
                        .resolve(artifact.packageRelativePath.replace('/', java.io.File.separatorChar));
                Files.createDirectories(destination.getParent());
                Files.copy(original, destination);
                String copiedHash = Hashing.sha256(destination);
                require(artifact.sha256.equalsIgnoreCase(copiedHash),
                        "Copied artifact hash mismatch: " + original);

                ArtifactSnapshot record = new ArtifactSnapshot();
                record.title = pkg.title;
                record.artifactType = artifact.artifactType;
                record.sourcePath = artifact.absolutePath;
                record.snapshotRelativePath = snapshotRoot.relativize(destination).toString().replace('\\', '/');
                record.sizeBytes = Files.size(destination);
                record.sha256 = copiedHash;
                audit.copiedArtifacts++;
                audit.copiedBytes += record.sizeBytes;

                if ("METADATA".equals(artifact.artifactType)) {
                    record.parsedProperties.putAll(readProperties(original));
                    audit.metadataArtifacts.add(record);
                    audit.metadataFiles++;
                } else {
                    inspectEntityArtifact(destination, record, audit);
                    audit.entityArtifacts.add(record);
                    audit.entityAndRiskFiles++;
                }
            }
        }
    }

    private static void inspectEntityArtifact(Path file, ArtifactSnapshot record, AuditManifest audit) throws Exception {
        String content = Files.readString(file, StandardCharsets.UTF_8).trim();
        try {
            JsonNode root = Files2.MAPPER.readTree(content);
            record.json = true;
            collectEntityKeys(root, audit.knownEntityKeys);
            record.entityKeyCount = countEntityKeys(root);
        } catch (Exception ignored) {
            record.json = false;
        }
    }

    private static List<DocumentContext> inspectDocuments(
            SourceInventory.Manifest source, Path enrichedRoot,
            Map<String, HybridEnricher.DocumentResult> enrichmentByDocument, AuditManifest audit) throws Exception {

        List<DocumentContext> contexts = new ArrayList<>();
        Set<String> seenLandlords = new HashSet<>();
        Set<String> seenForms = new HashSet<>();

        for (SourceInventory.PackageEntry pkg : source.packages) {
            for (SourceInventory.DocumentEntry sourceDoc : pkg.documents) {
                if (sourceDoc.htmlArtifacts.size() != 1) continue;
                String key = documentKey(pkg.title, sourceDoc.documentCode);
                HybridEnricher.DocumentResult enrichment = enrichmentByDocument.get(key);
                if (enrichment == null || !"OK".equals(enrichment.status)) {
                    audit.errors.add(key + ": missing successful enrichment-manifest row");
                    continue;
                }

                Path enriched = enrichedRoot.resolve(enrichment.outputRelativePath.replace('/', java.io.File.separatorChar));
                if (!Files.isRegularFile(enriched)) {
                    audit.errors.add(key + ": enriched file missing: " + enriched);
                    continue;
                }
                if (!Hashing.sha256(enriched).equalsIgnoreCase(enrichment.outputSha256)) {
                    audit.errors.add(key + ": enriched file hash differs from enrichment manifest");
                    continue;
                }

                SourceInventory.Artifact htmlArtifact = sourceDoc.htmlArtifacts.get(0);
                Path html = verifyArtifact(htmlArtifact);
                JsonNode document = Files2.MAPPER.readTree(enriched.toFile());
                DocumentAudit row = new DocumentAudit();
                row.title = pkg.title;
                row.documentCode = sourceDoc.documentCode;
                row.enrichedRelativePath = enrichedRoot.relativize(enriched).toString().replace('\\', '/');
                row.enrichedSha256 = enrichment.outputSha256;
                row.extractionMode = enrichment.mode;
                row.enrichmentWarnings = enrichment.warnings;

                JsonNode rules = array(document, "ground_truth_rules");
                row.groundTruthRules = rules.size();
                if (rules.size() != sourceDoc.groundTruthRuleCount) {
                    row.errors.add("ground-truth count differs: source="
                            + sourceDoc.groundTruthRuleCount + ", enriched=" + rules.size());
                }

                JsonNode metadata = document.path("document");
                row.landlordUri = text(metadata, "landlord_uri");
                row.formUri = text(metadata, "form_uri");
                if (row.landlordUri == null || !seenLandlords.add(row.landlordUri)) {
                    row.errors.add("missing or duplicate landlord URI: " + row.landlordUri);
                }
                if (row.formUri == null || !seenForms.add(row.formUri)) {
                    row.errors.add("missing or duplicate form URI: " + row.formUri);
                }

                Path metadataPath = MetadataSidecarResolver.resolve(html.toFile());
                if (!Files.isRegularFile(metadataPath)) {
                    row.errors.add("metadata sidecar is missing: " + metadataPath);
                } else {
                    Map<String, String> sourceProperties = readProperties(metadataPath);
                    Map<String, String> enrichedProperties = stringMap(metadata.path("html_metadata_properties"));
                    row.metadataProperties = sourceProperties.size();
                    row.metadataExactMatch = sourceProperties.equals(enrichedProperties);
                    if (!row.metadataExactMatch) row.errors.add("parsed metadata differs from raw sidecar");
                    if (!equalsNullable(row.landlordUri, sourceProperties.get("apollo:dcterms_identifier"))) {
                        row.errors.add("landlord URI differs from metadata sidecar");
                    }
                    if (!equalsNullable(row.formUri, sourceProperties.get("apollo:uri"))) {
                        row.errors.add("form URI differs from metadata sidecar");
                    }
                }

                validateHtmlSnapshot(html, document, row);
                inspectCanonicalGraph(document, row);
                countRules(rules, row);

                audit.documents.add(row);
                contexts.add(new DocumentContext(row, document, rules));
                audit.documentsAudited++;
                audit.actualGroundTruthRules += row.groundTruthRules;
                audit.parameterGroups += row.parameterGroups;
                audit.parameters += row.parameters;
                audit.providedValues += row.providedValues;
                audit.htmlObjects += row.htmlObjects;
                audit.canonicalObjects += row.canonicalObjects;
                audit.sourceInputControls += row.sourceInputControls;
                audit.canonicalInputControls += row.canonicalInputControls;
                audit.comments += row.comments;
                audit.relationships += row.relationships;
                for (String error : row.errors) audit.errors.add(key + ": " + error);
            }
        }

        for (DocumentContext context : contexts) {
            audit.cmsObjectsByLandlord.put(context.audit.landlordUri, context.cmsIds());
            audit.formUris.add(context.audit.formUri);
            audit.landlordUris.add(context.audit.landlordUri);
        }
        return contexts;
    }

    private static void validateHtmlSnapshot(Path html, JsonNode document, DocumentAudit row) throws Exception {
        org.jsoup.nodes.Document parsed = Jsoup.parse(html.toFile(), StandardCharsets.UTF_8.name());
        List<Node> nodes = new ArrayList<>();
        for (Node child : parsed.childNodes()) collectNodes(child, nodes);
        JsonNode snapshots = array(document, "html_objects");
        row.sourceHtmlNodes = nodes.size();
        row.htmlObjects = snapshots.size();
        if (nodes.size() != snapshots.size()) {
            row.errors.add("HTML-node count differs: source=" + nodes.size() + ", enriched=" + snapshots.size());
            return;
        }

        Map<Node, String> generatedIds = new IdentityHashMap<>();
        for (int i = 0; i < nodes.size(); i++) {
            generatedIds.put(nodes.get(i), String.format("html_%06d", i + 1));
        }

        Set<String> sourceCmsIds = new LinkedHashSet<>();
        Set<String> snapshotCmsIds = new LinkedHashSet<>();
        for (int i = 0; i < nodes.size(); i++) {
            Node node = nodes.get(i);
            JsonNode snapshot = snapshots.get(i);
            String tag = node instanceof Element element ? element.tagName() : null;
            Map<String, String> attributes = new LinkedHashMap<>();
            node.attributes().forEach(attribute -> attributes.put(attribute.getKey(), attribute.getValue()));
            String value = htmlNodeValue(node);

            if (!equalsNullable(generatedIds.get(node), text(snapshot, "id"))
                    || !equalsNullable(node.getClass().getSimpleName(), text(snapshot, "node_type"))
                    || !equalsNullable(node.nodeName(), text(snapshot, "node_name"))
                    || !equalsNullable(tag, text(snapshot, "tag"))
                    || !equalsNullable(generatedIds.get(node.parent()), text(snapshot, "parent_id"))
                    || snapshot.path("document_order").asInt(-1) != i + 1
                    || snapshot.path("sibling_index").asInt(-1) != node.siblingIndex()
                    || !attributes.equals(stringMap(snapshot.path("attributes")))
                    || !equalsNullable(emptyToNull(value), text(snapshot, "node_value"))) {
                row.errors.add("HTML snapshot differs at document order " + (i + 1));
                return;
            }

            collectCmsIds(attributes, sourceCmsIds);
            collectCmsIds(stringMap(snapshot.path("attributes")), snapshotCmsIds);
            if (node instanceof Element element
                    && ("input".equals(element.tagName()) || "select".equals(element.tagName()))) {
                row.sourceInputControls++;
            }
        }
        if (!sourceCmsIds.equals(snapshotCmsIds)) {
            row.errors.add("CMS-ID set differs between source HTML and enriched HTML snapshot");
        }
        row.cmsIds.addAll(snapshotCmsIds);

        JsonNode annotations = document.path("document").path("section_annotations");
        if (annotations.isArray()) {
            for (JsonNode pair : annotations) {
                if (pair.isArray() && !pair.isEmpty()) collectUuidTokens(pair.get(0).asText(), row.cmsIds);
            }
        }
    }

    private static void inspectCanonicalGraph(JsonNode document, DocumentAudit row) {
        JsonNode objects = array(document, "objects");
        row.canonicalObjects = objects.size();
        Set<String> ids = new HashSet<>();
        for (JsonNode object : objects) {
            String id = text(object, "id");
            if (id == null || !ids.add(id)) row.errors.add("missing or duplicate canonical object ID: " + id);
            JsonNode enrichment = object.path("html_enrichment");
            String cmsId = text(enrichment, "cms_id");
            if (cmsId != null) row.cmsIds.add(cmsId);
            String controlId = text(enrichment.path("input_control"), "control_id");
            if (controlId != null) {
                row.cmsIds.add(controlId);
                row.canonicalInputControls++;
            }
        }
        for (JsonNode object : objects) {
            String parent = text(object, "parent_id");
            if (parent != null && !ids.contains(parent)) {
                row.errors.add("canonical object has unresolved parent: " + parent);
            }
        }
        row.comments = array(document, "comments").size();
        row.relationships = array(document, "relationships").size();
        if (row.canonicalInputControls != row.sourceInputControls) {
            row.warnings.add("Only " + row.canonicalInputControls + " of " + row.sourceInputControls
                    + " source HTML controls were aligned onto canonical objects; all remain preserved"
                    + " in html_objects");
        }
    }

    private static void countRules(JsonNode rules, DocumentAudit row) {
        for (JsonNode rule : rules) {
            JsonNode groups = array(rule, "parameterGroups");
            row.parameterGroups += groups.size();
            for (JsonNode group : groups) {
                JsonNode parameters = array(group, "parameters");
                row.parameters += parameters.size();
                for (JsonNode parameter : parameters) {
                    if (parameter.path("providedValue").isObject()) row.providedValues++;
                }
            }
        }
    }

    private static void resolveRuleReferences(List<DocumentContext> contexts, AuditManifest audit) {
        for (DocumentContext context : contexts) {
            for (JsonNode rule : context.rules) {
                JsonNode groups = array(rule, "parameterGroups");
                for (int groupIndex = 0; groupIndex < groups.size(); groupIndex++) {
                    JsonNode parameters = array(groups.get(groupIndex), "parameters");
                    for (int parameterIndex = 0; parameterIndex < parameters.size(); parameterIndex++) {
                        JsonNode parameter = parameters.get(parameterIndex);
                        JsonNode value = parameter.path("providedValue");
                        if (!value.isObject()) continue;
                        String objectId = text(value, "objectId");
                        if (objectId == null) continue;

                        audit.objectReferences++;
                        String objectType = text(value, "objectType");
                        String landlord = text(value, "landlord");
                        Resolution resolution = resolve(objectType, objectId, landlord, audit);
                        audit.referenceResolutionByType
                                .computeIfAbsent(objectType == null ? "<missing>" : objectType,
                                        ignored -> new ResolutionCounts())
                                .increment(resolution.resolved);
                        if (resolution.resolved) {
                            audit.resolvedObjectReferences++;
                        } else {
                            audit.unresolvedObjectReferences++;
                            UnresolvedReference unresolved = new UnresolvedReference();
                            unresolved.title = context.audit.title;
                            unresolved.documentCode = context.audit.documentCode;
                            unresolved.ruleId = text(rule, "ruleId");
                            unresolved.ruleInstanceId = text(rule, "ruleInstanceId");
                            unresolved.ruleName = text(rule, "humanReadableName");
                            unresolved.groupIndex = groupIndex;
                            unresolved.parameterIndex = parameterIndex;
                            unresolved.parameterName = text(parameter, "parameterName");
                            unresolved.objectType = objectType;
                            unresolved.objectId = objectId;
                            unresolved.landlord = landlord;
                            unresolved.reason = resolution.reason;
                            audit.unresolvedReferences.add(unresolved);
                        }
                    }
                }
            }
        }
    }

    private static Resolution resolve(String objectType, String objectId, String landlord, AuditManifest audit) {
        if ("kcForm".equals(objectType)) {
            return audit.formUris.contains(objectId)
                    ? Resolution.yes()
                    : Resolution.no("form URI is outside this historical reference corpus");
        }
        if ("targetForm".equals(objectType)) {
            if (audit.landlordUris.contains(landlord)) return Resolution.yes();
            for (String known : audit.landlordUris) {
                if (known != null && known.endsWith('/' + objectId)) return Resolution.yes();
            }
            return Resolution.no("target-form landlord is outside this historical reference corpus");
        }
        if (landlord == null) return Resolution.no("object reference has no landlord URI");
        Set<String> ids = audit.cmsObjectsByLandlord.get(landlord);
        if (ids == null) return Resolution.no("landlord is outside this historical reference corpus");
        return ids.contains(objectId)
                ? Resolution.yes()
                : Resolution.no("object ID is absent from the referenced landlord's HTML snapshot");
    }

    private static void validateAggregateGate(SourceInventory.Manifest source,
                                              HybridEnricher.EnrichmentManifest enrichment, AuditManifest audit) {
        if (audit.documentsAudited != source.totals.htmlFiles) {
            audit.errors.add("Expected " + source.totals.htmlFiles + " audited documents, found "
                    + audit.documentsAudited);
        }
        if (audit.actualGroundTruthRules != source.totals.groundTruthRuleInstances) {
            audit.errors.add("Expected " + source.totals.groundTruthRuleInstances
                    + " rules, found " + audit.actualGroundTruthRules);
        }
        if (audit.copiedArtifacts != source.totals.metadataFiles + source.totals.entityListFiles) {
            audit.errors.add("Auxiliary artifact census differs from source manifest");
        }
        if (audit.objectReferences != audit.resolvedObjectReferences + audit.unresolvedObjectReferences) {
            audit.errors.add("Reference accounting does not balance");
        }
        if (audit.unresolvedObjectReferences != audit.unresolvedReferences.size()) {
            audit.errors.add("Unresolved reference ledger does not balance");
        }
        audit.enrichmentWarnings = enrichment.totalWarnings;
    }

    private static Map<String, HybridEnricher.DocumentResult> indexEnrichmentManifest(
            HybridEnricher.EnrichmentManifest enrichment) {
        Map<String, HybridEnricher.DocumentResult> result = new HashMap<>();
        for (HybridEnricher.DocumentResult row : enrichment.documents) {
            if (row.title != null && row.documentCode != null) {
                result.put(documentKey(row.title, row.documentCode), row);
            }
        }
        return result;
    }

    private static Path verifyArtifact(SourceInventory.Artifact artifact) throws Exception {
        Path file = Path.of(artifact.absolutePath).toAbsolutePath().normalize();
        require(Files.isRegularFile(file), "Source artifact is missing: " + file);
        require(artifact.sha256.equalsIgnoreCase(Hashing.sha256(file)),
                "Source artifact changed after inventory: " + file);
        return file;
    }

    private static Map<String, String> readProperties(Path file) throws Exception {
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(file)) {
            properties.loadFromXML(input);
        }
        Map<String, String> result = new TreeMap<>();
        for (String name : properties.stringPropertyNames()) {
            result.put(name, properties.getProperty(name));
        }
        return result;
    }

    private static Map<String, String> stringMap(JsonNode node) {
        Map<String, String> result = new LinkedHashMap<>();
        if (!node.isObject()) return result;
        node.fields().forEachRemaining(entry -> result.put(entry.getKey(), entry.getValue().asText()));
        return result;
    }

    private static JsonNode array(JsonNode parent, String field) {
        JsonNode value = parent.path(field);
        return value.isArray() ? value : Files2.MAPPER.createArrayNode();
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.isObject()) return null;
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static void collectNodes(Node node, List<Node> nodes) {
        nodes.add(node);
        for (Node child : node.childNodes()) collectNodes(child, nodes);
    }

    private static String htmlNodeValue(Node node) {
        if (node instanceof TextNode textNode) return textNode.getWholeText();
        if (node instanceof DataNode dataNode) return dataNode.getWholeData();
        if (node instanceof org.jsoup.nodes.Comment comment) return comment.getData();
        return node instanceof Element ? null : node.outerHtml();
    }

    private static void collectCmsIds(Map<String, String> attributes, Set<String> target) {
        String id = attributes.get("id");
        if (id != null && !id.isBlank()) target.add(id);
        collectUuidTokens(attributes.get("data-section-part-id"), target);
        collectUuidTokens(attributes.get("data-row-parent"), target);
        collectUuidTokens(attributes.get("data-row-target-cell"), target);
    }

    private static void collectUuidTokens(String value, Set<String> target) {
        if (value == null) return;
        Matcher matcher = UUID.matcher(value);
        while (matcher.find()) target.add(matcher.group());
    }

    private static void collectEntityKeys(JsonNode node, Set<String> target) {
        if (node == null) return;
        if (node.isObject()) {
            if (node.hasNonNull("id") && node.hasNonNull("title")) target.add(node.get("id").asText());
            node.elements().forEachRemaining(child -> collectEntityKeys(child, target));
        } else if (node.isArray()) {
            node.elements().forEachRemaining(child -> collectEntityKeys(child, target));
        }
    }

    private static int countEntityKeys(JsonNode node) {
        Set<String> keys = new HashSet<>();
        collectEntityKeys(node, keys);
        return keys.size();
    }

    private static String renderReport(AuditManifest audit) {
        StringBuilder out = new StringBuilder();
        out.append("# Enrichment Completeness Gate\n\n")
                .append("- Build: `").append(audit.buildId).append("`\n")
                .append("- Status: **").append(audit.status).append("**\n")
                .append("- Documents audited: **").append(audit.documentsAudited)
                .append(" / ").append(audit.expectedDocuments).append("**\n")
                .append("- Ground-truth rules: **").append(audit.actualGroundTruthRules)
                .append(" / ").append(audit.expectedGroundTruthRules).append("**\n")
                .append("- Parameter groups / parameters / values: **")
                .append(audit.parameterGroups).append(" / ").append(audit.parameters)
                .append(" / ").append(audit.providedValues).append("**\n")
                .append("- CMS object references: **").append(audit.objectReferences).append("**\n")
                .append("- Resolved in corpus: **").append(audit.resolvedObjectReferences).append("**\n")
                .append("- Explicitly unresolved: **").append(audit.unresolvedObjectReferences).append("**\n")
                .append("- Metadata files copied: **").append(audit.metadataFiles).append("**\n")
                .append("- Entity/risk files copied: **").append(audit.entityAndRiskFiles).append("**\n")
                .append("- Raw HTML nodes preserved: **").append(audit.htmlObjects).append("**\n")
                .append("- Source controls preserved in raw HTML snapshots: **")
                .append(audit.sourceInputControls).append("**\n")
                .append("- Controls aligned to canonical objects: **")
                .append(audit.canonicalInputControls).append("**\n")
                .append("- Existing alignment warnings retained: **")
                .append(audit.enrichmentWarnings).append("**\n")
                .append("- Blocking errors: **").append(audit.errors.size()).append("**\n\n");

        if (!audit.unresolvedReferences.isEmpty()) {
            out.append("## Explicit unresolved references\n\n")
                    .append("| Document | Rule | Parameter | Type | Object ID | Reason |\n")
                    .append("|---|---|---|---|---|---|\n");
            for (UnresolvedReference ref : audit.unresolvedReferences) {
                out.append('|').append(ref.documentCode)
                        .append('|').append(ref.ruleName)
                        .append('|').append(ref.parameterName)
                        .append('|').append(ref.objectType)
                        .append('|').append(ref.objectId)
                        .append('|').append(ref.reason).append("|\n");
            }
            out.append('\n');
        }

        if (!audit.errors.isEmpty()) {
            out.append("## Blocking errors\n\n");
            for (String error : audit.errors) out.append("- ").append(error).append('\n');
        }
        return out.toString();
    }

    private static void writeJson(Path path, Object value) throws IOException {
        Files.createDirectories(path.getParent());
        Files2.MAPPER.writeValue(path.toFile(), value);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private static boolean equalsNullable(Object left, Object right) {
        return left == null ? right == null : left.equals(right);
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static String documentKey(String title, String code) {
        return title + "\u0000" + code;
    }

    private record Resolution(boolean resolved, String reason) {
        static Resolution yes() { return new Resolution(true, null); }
        static Resolution no(String reason) { return new Resolution(false, reason); }
    }

    private record DocumentContext(DocumentAudit audit, JsonNode document, JsonNode rules) {
        Set<String> cmsIds() { return audit.cmsIds; }
    }

    public static final class AuditManifest {
        public String buildId;
        public String startedAt;
        public String completedAt;
        public String status;
        public String sourceManifestSha256;
        public String enrichmentManifestSha256;
        public int expectedDocuments;
        public int documentsAudited;
        public int expectedGroundTruthRules;
        public int actualGroundTruthRules;
        public long parameterGroups;
        public long parameters;
        public long providedValues;
        public long objectReferences;
        public long resolvedObjectReferences;
        public long unresolvedObjectReferences;
        public long canonicalObjects;
        public long htmlObjects;
        public long sourceInputControls;
        public long canonicalInputControls;
        public long comments;
        public long relationships;
        public int enrichmentWarnings;
        public int copiedArtifacts;
        public long copiedBytes;
        public int metadataFiles;
        public int entityAndRiskFiles;
        public List<DocumentAudit> documents = new ArrayList<>();
        public List<ArtifactSnapshot> metadataArtifacts = new ArrayList<>();
        public List<ArtifactSnapshot> entityArtifacts = new ArrayList<>();
        public Map<String, ResolutionCounts> referenceResolutionByType = new TreeMap<>();
        public List<UnresolvedReference> unresolvedReferences = new ArrayList<>();
        public List<String> errors = new ArrayList<>();

        @JsonIgnore
        public Map<String, Set<String>> cmsObjectsByLandlord = new HashMap<>();
        @JsonIgnore
        public Set<String> formUris = new HashSet<>();
        @JsonIgnore
        public Set<String> landlordUris = new HashSet<>();
        @JsonIgnore
        public Set<String> knownEntityKeys = new HashSet<>();
    }

    public static final class DocumentAudit {
        public String title;
        public String documentCode;
        public String extractionMode;
        public String enrichedRelativePath;
        public String enrichedSha256;
        public String landlordUri;
        public String formUri;
        public int groundTruthRules;
        public long parameterGroups;
        public long parameters;
        public long providedValues;
        public int metadataProperties;
        public boolean metadataExactMatch;
        public int sourceHtmlNodes;
        public int htmlObjects;
        public int canonicalObjects;
        public int sourceInputControls;
        public int canonicalInputControls;
        public int comments;
        public int relationships;
        public int enrichmentWarnings;
        public List<String> warnings = new ArrayList<>();
        public List<String> errors = new ArrayList<>();

        @JsonIgnore
        public Set<String> cmsIds = new LinkedHashSet<>();
    }

    public static final class ArtifactSnapshot {
        public String title;
        public String artifactType;
        public String sourcePath;
        public String snapshotRelativePath;
        public long sizeBytes;
        public String sha256;
        public Map<String, String> parsedProperties = new TreeMap<>();
        public boolean json;
        public int entityKeyCount;
    }

    public static final class ResolutionCounts {
        public long resolved;
        public long unresolved;

        void increment(boolean success) {
            if (success) resolved++; else unresolved++;
        }
    }

    public static final class UnresolvedReference {
        public String title;
        public String documentCode;
        public String ruleId;
        public String ruleInstanceId;
        public String ruleName;
        public int groupIndex;
        public int parameterIndex;
        public String parameterName;
        public String objectType;
        public String objectId;
        public String landlord;
        public String reason;
    }
}
