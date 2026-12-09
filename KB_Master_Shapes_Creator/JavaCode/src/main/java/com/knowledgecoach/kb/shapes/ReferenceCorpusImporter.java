package com.knowledgecoach.kb.shapes;

import com.knowledgecoach.kb.shapes.manifest.CompletenessManifestModel;
import com.knowledgecoach.kb.shapes.manifest.EnrichmentManifestModel;
import com.knowledgecoach.kb.shapes.manifest.SourceManifestModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Step 11.5 importer for the complete historical CommercialTitle object and rule graph.
 *
 * <p>The importer preassigns stable document/object keys, then writes the entire build in one
 * SQLite transaction. Objects from all 150 documents are inserted before rules so cross-document
 * parameters can bind without disabling foreign keys. Any mismatch or exception rolls back the
 * build row and every dependent row.</p>
 */
public final class ReferenceCorpusImporter {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final Pattern UUID = Pattern.compile(
            "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final int BATCH_SIZE = 1_000;

    private ReferenceCorpusImporter() {}

    public static void main(String[] args) throws Exception {
        Config config = Config.parse(args);
        if (config.help) {
            System.out.println("Usage: ReferenceCorpusImporter --manifest <source_manifest.json> "
                    + "--db <database> --catalog <Rule_Catalog.json>");
            return;
        }

        Path sourceManifestPath = config.manifest.toAbsolutePath().normalize();
        SourceManifestModel.Manifest source = MAPPER.readValue(
                sourceManifestPath.toFile(), SourceManifestModel.Manifest.class);
        require("SOURCE_INVENTORY_COMPLETE".equals(source.status), "Source manifest is not complete");

        Path stagingRoot = sourceManifestPath.getParent();
        require(stagingRoot != null && stagingRoot.getParent() != null
                        && "staging".equals(stagingRoot.getParent().getFileName().toString())
                        && source.buildId.equals(stagingRoot.getFileName().toString()),
                "Source manifest must sit in <artifactRoot>/staging/<buildId>: " + sourceManifestPath);
        Path enrichmentManifestPath = stagingRoot.resolve("enrichment_manifest.json");
        Path completenessManifestPath = stagingRoot.resolve("validation/completeness_manifest.json");
        EnrichmentManifestModel.EnrichmentManifest enrichment = MAPPER.readValue(
                enrichmentManifestPath.toFile(), EnrichmentManifestModel.EnrichmentManifest.class);
        CompletenessManifestModel.AuditManifest completeness = MAPPER.readValue(
                completenessManifestPath.toFile(), CompletenessManifestModel.AuditManifest.class);
        require("ENRICHMENT_COMPLETE".equals(enrichment.status), "Enrichment is not complete");
        require("COMPLETENESS_GATE_PASSED".equals(completeness.status),
                "Completeness gate has not passed");

        Path enrichedRoot = stagingRoot.resolve("Enriched");
        BuildPlan plan = buildPlan(source, enrichment, enrichedRoot);
        plan.sourceManifestPath = sourceManifestPath;
        plan.enrichmentManifestPath = enrichmentManifestPath;
        plan.completenessManifestPath = completenessManifestPath;
        plan.ruleCatalogPath = config.catalog.toAbsolutePath().normalize();
        plan.artifactRoot = stagingRoot.getParent().getParent();
        plan.stats.unresolvedReferences = completeness.unresolvedObjectReferences;
        plan.stats.catalogRules = array(MAPPER.readTree(plan.ruleCatalogPath.toFile()), "rules").size();
        require(plan.documents.size() == source.totals.htmlFiles,
                "Planned document count differs from source manifest");
        require(plan.expectedRules == source.totals.groundTruthRuleInstances,
                "Planned rule count differs from source manifest");

        ImportManifest imported = new ImportManifest();
        imported.buildId = source.buildId;
        imported.startedAt = Instant.now().toString();
        imported.databasePath = config.database.toAbsolutePath().normalize().toString();
        imported.expected = plan.stats.copy();

        try (InheritanceDatabase database = InheritanceDatabase.open(config.database)) {
            require(database.currentSchemaVersion() >= 5,
                    "Reference import requires inheritance schema version 5 or later");
            database.inTransaction(connection -> {
                importBuild(connection, source, enrichment, completeness, plan, imported);
                return null;
            });
            database.checkpointWal();
        }

        imported.completedAt = Instant.now().toString();
        imported.status = "REFERENCE_IMPORT_COMPLETE";
        imported.databaseSha256 = sha256(config.database.toAbsolutePath().normalize());
        Path manifestOut = stagingRoot.resolve("validation/reference_import_manifest.json");
        Path reportOut = stagingRoot.resolve("validation/reference_import_report.md");
        MAPPER.writeValue(manifestOut.toFile(), imported);
        Files.writeString(reportOut, renderReport(imported), StandardCharsets.UTF_8);

        System.out.println("Reference corpus import " + imported.status);
        System.out.println("  build:             " + imported.buildId);
        System.out.println("  documents:         " + imported.actual.documents);
        System.out.println("  objects:           " + imported.actual.objects);
        System.out.println("    canonical:       " + imported.actual.canonicalObjects);
        System.out.println("    raw HTML:        " + imported.actual.htmlObjects);
        System.out.println("    section anchors: " + imported.actual.syntheticSections);
        System.out.println("  controls/options:  " + imported.actual.controls + " / " + imported.actual.options);
        System.out.println("  comments/anchors:  " + imported.actual.comments + " / " + imported.actual.commentAnchors);
        System.out.println("  rules/groups/params: " + imported.actual.rules + " / "
                + imported.actual.parameterGroups + " / " + imported.actual.parameters);
        System.out.println("  object refs:       " + imported.actual.objectReferences);
        System.out.println("  unresolved refs:   " + imported.actual.unresolvedReferences);
        System.out.println("  database:          " + imported.databasePath);
        System.out.println("  report:            " + reportOut);
    }

    private static BuildPlan buildPlan(
            SourceManifestModel.Manifest source,
            EnrichmentManifestModel.EnrichmentManifest enrichment,
            Path enrichedRoot) throws Exception {
        BuildPlan plan = new BuildPlan();
        Map<String, EnrichmentManifestModel.DocumentResult> enrichedByKey = new HashMap<>();
        for (EnrichmentManifestModel.DocumentResult row : enrichment.documents) {
            if ("OK".equals(row.status)) enrichedByKey.put(key(row.title, row.documentCode), row);
        }

        long nextDocumentId = 1;
        long nextObjectPk = 1;
        for (SourceManifestModel.PackageEntry pkg : source.packages) {
            for (SourceManifestModel.DocumentEntry sourceDoc : pkg.documents) {
                if (sourceDoc.htmlArtifacts.size() != 1) continue;
                EnrichmentManifestModel.DocumentResult enriched =
                        enrichedByKey.get(key(pkg.title, sourceDoc.documentCode));
                require(enriched != null, "Missing enrichment row for " + pkg.title + "/" + sourceDoc.documentCode);
                Path file = enrichedRoot.resolve(enriched.outputRelativePath.replace(
                        '/', java.io.File.separatorChar));
                require(Files.isRegularFile(file), "Missing enriched file: " + file);
                require(sha256(file).equalsIgnoreCase(enriched.outputSha256),
                        "Enriched hash mismatch: " + file);
                JsonNode root = MAPPER.readTree(file.toFile());
                JsonNode metadata = root.path("document");

                DocumentPlan document = new DocumentPlan();
                document.documentId = nextDocumentId++;
                document.title = pkg.title;
                document.code = sourceDoc.documentCode;
                document.family = family(sourceDoc.documentCode);
                document.enrichedPath = file;
                document.enrichedRelativePath = planRelative(enrichedRoot, file);
                document.enrichedSha256 = enriched.outputSha256;
                document.extractionMode = enriched.mode;
                document.landlordUri = text(metadata, "landlord_uri");
                document.formUri = text(metadata, "form_uri");
                document.htmlArtifact = sourceDoc.htmlArtifacts.get(0);
                document.wordArtifact = sourceDoc.wordArtifacts.isEmpty() ? null : sourceDoc.wordArtifacts.get(0);
                require(document.landlordUri != null && document.formUri != null,
                        "Missing document URIs for " + document.code);

                JsonNode canonical = array(root, "objects");
                JsonNode html = array(root, "html_objects");
                document.canonicalStartPk = nextObjectPk;
                document.canonicalCount = canonical.size();
                nextObjectPk += canonical.size();
                document.htmlStartPk = nextObjectPk;
                document.htmlCount = html.size();
                nextObjectPk += html.size();

                TreeSet<String> sections = collectSectionIds(root);
                document.sectionIds.addAll(sections);
                document.sectionStartPk = nextObjectPk;
                nextObjectPk += sections.size();

                plan.documents.add(document);
                require(plan.documentByLandlord.put(document.landlordUri, document) == null,
                        "Duplicate landlord URI: " + document.landlordUri);
                require(plan.documentByFormUri.put(document.formUri, document) == null,
                        "Duplicate form URI: " + document.formUri);

                for (int i = 0; i < canonical.size(); i++) {
                    JsonNode object = canonical.get(i);
                    String cmsId = text(object.path("html_enrichment"), "cms_id");
                    if (cmsId != null) putUnique(plan.canonicalCmsObject,
                            cmsKey(document.landlordUri, cmsId), document.canonicalStartPk + i);
                }
                for (int i = 0; i < html.size(); i++) {
                    JsonNode object = html.get(i);
                    String cmsId = text(object.path("attributes"), "id");
                    if (cmsId != null) putUnique(plan.htmlCmsObject,
                            cmsKey(document.landlordUri, cmsId), document.htmlStartPk + i);
                    if ("input".equals(text(object, "tag")) || "select".equals(text(object, "tag"))) {
                        plan.stats.controls++;
                    }
                    if ("option".equals(text(object, "tag"))) plan.stats.options++;
                }
                for (int i = 0; i < document.sectionIds.size(); i++) {
                    putUnique(plan.sectionObject,
                            cmsKey(document.landlordUri, document.sectionIds.get(i)),
                            document.sectionStartPk + i);
                }

                plan.stats.documents++;
                plan.stats.canonicalObjects += canonical.size();
                plan.stats.htmlObjects += html.size();
                plan.stats.syntheticSections += sections.size();
                plan.stats.objects += canonical.size() + html.size() + sections.size();
                plan.stats.comments += array(root, "comments").size();
                for (JsonNode comment : array(root, "comments")) {
                    plan.stats.commentAnchors += array(comment, "anchors").size();
                }
                JsonNode rules = array(root, "ground_truth_rules");
                plan.expectedRules += rules.size();
                plan.stats.rules += rules.size();
                for (JsonNode rule : rules) {
                    JsonNode groups = array(rule, "parameterGroups");
                    plan.stats.parameterGroups += groups.size();
                    for (JsonNode group : groups) {
                        JsonNode parameters = array(group, "parameters");
                        plan.stats.parameters += parameters.size();
                        for (JsonNode parameter : parameters) {
                            JsonNode value = parameter.path("providedValue");
                            if (value.isObject() && text(value, "objectId") != null) {
                                plan.stats.objectReferences++;
                            }
                        }
                    }
                }
                plan.stats.metadataEntries += metadata.path("html_metadata_properties").size();
            }
        }
        plan.nextObjectPk = nextObjectPk;
        plan.stats.sourceArtifacts = source.totals.artifacts + plan.documents.size();
        return plan;
    }

    private static void importBuild(
            Connection connection,
            SourceManifestModel.Manifest source,
            EnrichmentManifestModel.EnrichmentManifest enrichment,
            CompletenessManifestModel.AuditManifest completeness,
            BuildPlan plan,
            ImportManifest imported) throws Exception {
        require(!exists(connection, "SELECT 1 FROM ref_build WHERE build_id = ?", source.buildId),
                "Reference build already exists: " + source.buildId);

        insertBuild(connection, source, plan);
        Map<String, Long> artifacts = insertArtifacts(connection, source, plan);
        insertDocuments(connection, source.buildId, plan);
        insertCatalog(connection, source.buildId, plan.ruleCatalogPath, plan.stats);

        Counters counters = new Counters();
        for (DocumentPlan document : plan.documents) {
            JsonNode root = MAPPER.readTree(document.enrichedPath.toFile());
            insertObjects(connection, source.buildId, document, root, plan, counters);
        }
        for (DocumentPlan document : plan.documents) {
            JsonNode root = MAPPER.readTree(document.enrichedPath.toFile());
            insertDocumentDetails(connection, source.buildId, document, root, plan, artifacts, counters);
        }
        insertFormAssociations(connection, source.buildId, plan, counters);

        validateImportedBuild(connection, source, enrichment, completeness, plan, counters);
        imported.actual = readActualStats(connection, source.buildId);
        imported.actual.canonicalObjects = plan.stats.canonicalObjects;
        imported.actual.htmlObjects = plan.stats.htmlObjects;
        imported.actual.syntheticSections = plan.stats.syntheticSections;
        imported.actual.objectReferences = counters.objectReferences;
        imported.actual.unresolvedReferences = counters.unresolvedReferences;
        imported.catalogRules = counters.catalogRules;
        imported.relationships = counters.relationships;
        imported.formAssociations = counters.formAssociations;
        imported.objectAttributes = counters.objectAttributes;
        imported.validationRows = counters.validationRows;
        imported.foreignKeyErrors = 0;
    }

    private static void insertBuild(
            Connection connection, SourceManifestModel.Manifest source, BuildPlan plan) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_build(
                    build_id, created_at, source_description, extractor_version, status,
                    active_flag, artifact_root, source_manifest_sha256,
                    enrichment_manifest_sha256, completeness_manifest_sha256, created_by, notes)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?)""")) {
            int p = 1;
            statement.setString(p++, source.buildId);
            statement.setString(p++, Instant.now().toString());
            statement.setString(p++, "Lossless historical reference corpus " + source.buildId);
            statement.setString(p++, "ReferenceCorpusImporter/1.0");
            statement.setString(p++, "STAGING");
            statement.setInt(p++, 0);
            statement.setString(p++, plan.artifactRoot.toString());
            statement.setString(p++, sha256(plan.sourceManifestPath));
            statement.setString(p++, sha256(plan.enrichmentManifestPath));
            statement.setString(p++, sha256(plan.completenessManifestPath));
            statement.setString(p++, System.getProperty("user.name", "unknown"));
            statement.setString(p, "Imported transactionally after the enrichment completeness gate passed; publication is a separate step.");
            statement.executeUpdate();
        }
    }

    private static Map<String, Long> insertArtifacts(
            Connection connection, SourceManifestModel.Manifest source, BuildPlan plan) throws Exception {
        Map<String, Long> bySourcePath = new HashMap<>();
        long artifactPk = 1;
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_source_artifact(
                    artifact_pk, build_id, source_title, artifact_type, document_code,
                    source_path, snapshot_path, sha256, size_bytes, modified_at, raw_metadata_json)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)""")) {
            int pending = 0;
            for (SourceManifestModel.PackageEntry pkg : source.packages) {
                for (SourceManifestModel.Artifact artifact : pkg.artifacts) {
                    Path sourcePath = Path.of(artifact.absolutePath).toAbsolutePath().normalize();
                    require(Files.isRegularFile(sourcePath), "Missing source artifact: " + sourcePath);
                    require(sha256(sourcePath).equalsIgnoreCase(artifact.sha256),
                            "Source artifact hash mismatch: " + sourcePath);
                    String snapshot = snapshotPath(plan, pkg.title, artifact);
                    int p = 1;
                    statement.setLong(p++, artifactPk);
                    statement.setString(p++, source.buildId);
                    statement.setString(p++, pkg.title);
                    statement.setString(p++, artifact.artifactType);
                    setString(statement, p++, artifact.documentCode);
                    statement.setString(p++, sourcePath.toString());
                    setString(statement, p++, snapshot);
                    statement.setString(p++, artifact.sha256);
                    statement.setLong(p++, artifact.sizeBytes);
                    setString(statement, p++, artifact.modifiedAt);
                    statement.setString(p, MAPPER.writeValueAsString(artifact));
                    statement.addBatch();
                    bySourcePath.put(pathKey(sourcePath), artifactPk++);
                    if (++pending == BATCH_SIZE) { statement.executeBatch(); pending = 0; }
                }
            }
            for (DocumentPlan document : plan.documents) {
                int p = 1;
                statement.setLong(p++, artifactPk);
                statement.setString(p++, source.buildId);
                statement.setString(p++, document.title);
                statement.setString(p++, "ENRICHED");
                statement.setString(p++, document.code);
                statement.setString(p++, document.enrichedPath.toString());
                statement.setString(p++, document.enrichedRelativePath);
                statement.setString(p++, document.enrichedSha256);
                statement.setLong(p++, Files.size(document.enrichedPath));
                statement.setString(p++, Files.getLastModifiedTime(document.enrichedPath).toInstant().toString());
                statement.setString(p, "{\"generatedBy\":\"HybridReferenceCorpusEnricher\"}");
                statement.addBatch();
                bySourcePath.put(pathKey(document.enrichedPath), artifactPk++);
                if (++pending == BATCH_SIZE) { statement.executeBatch(); pending = 0; }
            }
            if (pending > 0) statement.executeBatch();
        }
        require(artifactPk - 1 == plan.stats.sourceArtifacts,
                "Artifact plan mismatch: " + (artifactPk - 1) + " vs " + plan.stats.sourceArtifacts);
        return bySourcePath;
    }

    private static String snapshotPath(
            BuildPlan plan, String title, SourceManifestModel.Artifact artifact) {
        if (!("METADATA".equals(artifact.artifactType)
                || "ENTITY_LIST".equals(artifact.artifactType)
                || "GEN_SUM".equals(artifact.artifactType))) return null;
        Path candidate = plan.sourceManifestPath.getParent().resolve("source_snapshot")
                .resolve(title).resolve(artifact.packageRelativePath.replace('/', java.io.File.separatorChar));
        return Files.isRegularFile(candidate) ? candidate.toString() : null;
    }

    private static void insertDocuments(Connection connection, String buildId, BuildPlan plan) throws Exception {
        try (PreparedStatement documentStatement = connection.prepareStatement("""
                INSERT INTO ref_document(
                    document_id, build_id, source_title, family, form_code, landlord_uri,
                    form_uri, source_path, source_hash, extraction_mode, object_count,
                    control_count, rule_count, raw_document_json)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)""");
             PreparedStatement aliasStatement = connection.prepareStatement("""
                INSERT INTO ref_document_alias(build_id, document_id, alias_type, alias_value, source)
                VALUES(?,?,?,?,?)""")) {
            int docPending = 0;
            int aliasPending = 0;
            for (DocumentPlan document : plan.documents) {
                JsonNode root = MAPPER.readTree(document.enrichedPath.toFile());
                JsonNode metadata = root.path("document");
                int controlCount = 0;
                for (JsonNode object : array(root, "html_objects")) {
                    String tag = text(object, "tag");
                    if ("input".equals(tag) || "select".equals(tag)) controlCount++;
                }
                int p = 1;
                documentStatement.setLong(p++, document.documentId);
                documentStatement.setString(p++, buildId);
                documentStatement.setString(p++, document.title);
                documentStatement.setString(p++, document.family);
                documentStatement.setString(p++, document.code);
                documentStatement.setString(p++, document.landlordUri);
                documentStatement.setString(p++, document.formUri);
                documentStatement.setString(p++, document.htmlArtifact.absolutePath);
                documentStatement.setString(p++, document.htmlArtifact.sha256);
                documentStatement.setString(p++, document.extractionMode);
                documentStatement.setLong(p++, document.canonicalCount + document.htmlCount + document.sectionIds.size());
                documentStatement.setInt(p++, controlCount);
                documentStatement.setInt(p++, array(root, "ground_truth_rules").size());
                documentStatement.setString(p, MAPPER.writeValueAsString(metadata));
                documentStatement.addBatch();
                if (++docPending == BATCH_SIZE) { documentStatement.executeBatch(); docPending = 0; }

                aliasPending += addAlias(aliasStatement, buildId, document.documentId,
                        "FORM_CODE:" + document.title, document.code, "source filename");
                aliasPending += addAlias(aliasStatement, buildId, document.documentId,
                        "LANDLORD_URI", document.landlordUri, "HTML metadata");
                aliasPending += addAlias(aliasStatement, buildId, document.documentId,
                        "FORM_URI", document.formUri, "HTML metadata");
                aliasPending += addAlias(aliasStatement, buildId, document.documentId,
                        "HTML_FILENAME:" + document.title,
                        Path.of(document.htmlArtifact.absolutePath).getFileName().toString(), "source inventory");
                if (document.wordArtifact != null) {
                    aliasPending += addAlias(aliasStatement, buildId, document.documentId,
                            "WORD_FILENAME:" + document.title,
                            Path.of(document.wordArtifact.absolutePath).getFileName().toString(), "source inventory");
                }
                if (aliasPending >= BATCH_SIZE) { aliasStatement.executeBatch(); aliasPending = 0; }
            }
            if (docPending > 0) documentStatement.executeBatch();
            if (aliasPending > 0) aliasStatement.executeBatch();
        }
    }

    private static int addAlias(
            PreparedStatement statement, String buildId, long documentId,
            String type, String value, String source) throws SQLException {
        if (value == null) return 0;
        statement.setString(1, buildId);
        statement.setLong(2, documentId);
        statement.setString(3, type);
        statement.setString(4, value);
        statement.setString(5, source);
        statement.addBatch();
        return 1;
    }

    private static void insertCatalog(
            Connection connection, String buildId, Path catalogPath, ImportStats stats) throws Exception {
        require(Files.isRegularFile(catalogPath), "Missing rule catalog: " + catalogPath);
        JsonNode root = MAPPER.readTree(catalogPath.toFile());
        Map<String, String> categoryNames = new HashMap<>();
        for (JsonNode category : array(root, "ruleCategories")) {
            categoryNames.put(text(category, "categoryId"),
                    first(text(category, "humanReadableName"), text(category, "name")));
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_rule_catalog_snapshot(
                    catalog_rule_pk, build_id, rule_id, category_id, rule_name,
                    description_text, detector_status, raw_rule_catalog_json)
                VALUES(?,?,?,?,?,?,?,?)""")) {
            long pk = 1;
            for (JsonNode rule : array(root, "rules")) {
                int p = 1;
                statement.setLong(p++, pk++);
                statement.setString(p++, buildId);
                statement.setString(p++, requiredText(rule, "ruleId"));
                setString(statement, p++, text(rule, "categoryId"));
                statement.setString(p++, requiredText(rule, "humanReadableName"));
                setString(statement, p++, text(rule, "descriptionText"));
                setString(statement, p++, text(rule, "detectorStatus"));
                statement.setString(p, MAPPER.writeValueAsString(rule));
                statement.addBatch();
            }
            statement.executeBatch();
            stats.catalogRules = pk - 1;
        }
    }

    private static void insertObjects(
            Connection connection, String buildId, DocumentPlan document, JsonNode root,
            BuildPlan plan, Counters counters) throws Exception {
        JsonNode canonical = array(root, "objects");
        JsonNode html = array(root, "html_objects");
        Map<String, Long> canonicalById = new HashMap<>();
        Map<String, Long> htmlById = new HashMap<>();
        for (int i = 0; i < canonical.size(); i++) {
            canonicalById.put(requiredText(canonical.get(i), "id"), document.canonicalStartPk + i);
        }
        for (int i = 0; i < html.size(); i++) {
            htmlById.put(requiredText(html.get(i), "id"), document.htmlStartPk + i);
        }

        String insertSql = """
                INSERT INTO ref_document_object(
                    object_pk, build_id, document_id, original_cms_id, canonical_id,
                    parent_object_pk, object_type, source_layer, sequence_index,
                    table_ordinal, row_ordinal, cell_ordinal, row_span, column_span,
                    displayed_text, normalized_text, raw_object_json)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""";
        try (PreparedStatement objectStatement = connection.prepareStatement(insertSql);
             PreparedStatement attributeStatement = connection.prepareStatement("""
                INSERT INTO ref_object_attribute(
                    build_id, object_pk, attribute_name, attribute_value,
                    source_layer, sequence_index, raw_attribute_json)
                VALUES(?,?,?,?,?,?,?)""")) {
            int objectPending = 0;
            int attributePending = 0;
            Map<String, Coordinates> coordinates = coordinateCanonical(canonical);
            for (int i = 0; i < canonical.size(); i++) {
                JsonNode object = canonical.get(i);
                String id = requiredText(object, "id");
                long pk = document.canonicalStartPk + i;
                Coordinates coordinate = coordinates.get(id);
                int p = 1;
                objectStatement.setLong(p++, pk);
                objectStatement.setString(p++, buildId);
                objectStatement.setLong(p++, document.documentId);
                setString(objectStatement, p++, text(object.path("html_enrichment"), "cms_id"));
                objectStatement.setString(p++, id);
                setLong(objectStatement, p++, canonicalById.get(text(object, "parent_id")));
                objectStatement.setString(p++, first(text(object, "type"), "unknown"));
                objectStatement.setString(p++, "CANONICAL");
                objectStatement.setInt(p++, object.path("order_index").asInt(i + 1));
                setInteger(objectStatement, p++, coordinate == null ? null : coordinate.table);
                setInteger(objectStatement, p++, coordinate == null ? null : coordinate.row);
                setInteger(objectStatement, p++, coordinate == null ? null : coordinate.cell);
                setInteger(objectStatement, p++, intValue(object, "row_span", "rowSpan"));
                setInteger(objectStatement, p++, intValue(object, "column_span", "col_span", "colSpan"));
                setString(objectStatement, p++, text(object, "text"));
                setString(objectStatement, p++, normalize(text(object, "text")));
                objectStatement.setString(p, MAPPER.writeValueAsString(object));
                objectStatement.addBatch();
                if (++objectPending == BATCH_SIZE) { objectStatement.executeBatch(); objectPending = 0; }

                attributePending += addAttributes(attributeStatement, buildId, pk,
                        object.path("properties"), "CANONICAL_PROPERTY");
                attributePending += addAttributes(attributeStatement, buildId, pk,
                        object.path("html_enrichment").path("raw_attributes"), "HTML_ENRICHMENT");
                counters.objectAttributes += attributeCount(object.path("properties"));
                counters.objectAttributes += attributeCount(object.path("html_enrichment").path("raw_attributes"));
                if (attributePending >= BATCH_SIZE) {
                    if (objectPending > 0) { objectStatement.executeBatch(); objectPending = 0; }
                    attributeStatement.executeBatch();
                    attributePending = 0;
                }
            }
            for (int i = 0; i < html.size(); i++) {
                JsonNode object = html.get(i);
                String id = requiredText(object, "id");
                long pk = document.htmlStartPk + i;
                int p = 1;
                objectStatement.setLong(p++, pk);
                objectStatement.setString(p++, buildId);
                objectStatement.setLong(p++, document.documentId);
                setString(objectStatement, p++, text(object.path("attributes"), "id"));
                objectStatement.setString(p++, id);
                setLong(objectStatement, p++, htmlById.get(text(object, "parent_id")));
                objectStatement.setString(p++, "html:" + first(text(object, "tag"), text(object, "node_type"), "node"));
                objectStatement.setString(p++, "HTML");
                objectStatement.setInt(p++, object.path("document_order").asInt(i + 1));
                for (int n = 0; n < 5; n++) objectStatement.setNull(p++, java.sql.Types.INTEGER);
                setString(objectStatement, p++, text(object, "node_value"));
                setString(objectStatement, p++, normalize(text(object, "node_value")));
                objectStatement.setString(p, MAPPER.writeValueAsString(object));
                objectStatement.addBatch();
                if (++objectPending == BATCH_SIZE) { objectStatement.executeBatch(); objectPending = 0; }

                attributePending += addAttributes(attributeStatement, buildId, pk,
                        object.path("attributes"), "HTML_ATTRIBUTE");
                counters.objectAttributes += attributeCount(object.path("attributes"));
                if (attributePending >= BATCH_SIZE) {
                    if (objectPending > 0) { objectStatement.executeBatch(); objectPending = 0; }
                    attributeStatement.executeBatch();
                    attributePending = 0;
                }
            }
            for (int i = 0; i < document.sectionIds.size(); i++) {
                String section = document.sectionIds.get(i);
                long pk = document.sectionStartPk + i;
                int p = 1;
                objectStatement.setLong(p++, pk);
                objectStatement.setString(p++, buildId);
                objectStatement.setLong(p++, document.documentId);
                objectStatement.setString(p++, section);
                objectStatement.setString(p++, "section::" + section);
                objectStatement.setNull(p++, java.sql.Types.INTEGER);
                objectStatement.setString(p++, "section");
                objectStatement.setString(p++, "SYNTHETIC_SECTION");
                objectStatement.setInt(p++, i + 1);
                for (int n = 0; n < 5; n++) objectStatement.setNull(p++, java.sql.Types.INTEGER);
                objectStatement.setNull(p++, java.sql.Types.VARCHAR);
                objectStatement.setNull(p++, java.sql.Types.VARCHAR);
                objectStatement.setString(p, "{\"derivedFrom\":\"data-section-part-id\",\"sectionId\":\"" + section + "\"}");
                objectStatement.addBatch();
                if (++objectPending == BATCH_SIZE) { objectStatement.executeBatch(); objectPending = 0; }
            }
            if (objectPending > 0) objectStatement.executeBatch();
            if (attributePending > 0) attributeStatement.executeBatch();
        }
    }

    private static void insertDocumentDetails(
            Connection connection, String buildId, DocumentPlan document, JsonNode root,
            BuildPlan plan, Map<String, Long> artifacts, Counters counters) throws Exception {
        insertMetadata(connection, buildId, document, root, artifacts);
        insertControls(connection, buildId, document, root, counters);
        insertComments(connection, buildId, document, root, counters);
        insertRelationships(connection, buildId, document, root, plan, counters);
        insertRules(connection, buildId, document, root, plan, counters);
    }

    private static void insertMetadata(
            Connection connection, String buildId, DocumentPlan document, JsonNode root,
            Map<String, Long> artifacts) throws Exception {
        JsonNode properties = root.path("document").path("html_metadata_properties");
        if (!properties.isObject()) return;
        Path sidecar = MetadataSidecarResolver.resolve(Path.of(document.htmlArtifact.absolutePath).toFile())
                .toAbsolutePath().normalize();
        Long artifactPk = artifacts.get(pathKey(sidecar));
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_metadata_entry(
                    build_id, document_id, metadata_key, metadata_value,
                    source_artifact_pk, raw_entry_json)
                VALUES(?,?,?,?,?,?)""")) {
            var fields = properties.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                statement.setString(1, buildId);
                statement.setLong(2, document.documentId);
                statement.setString(3, field.getKey());
                setString(statement, 4, scalarText(field.getValue()));
                setLong(statement, 5, artifactPk);
                statement.setString(6, MAPPER.createObjectNode()
                        .put("key", field.getKey()).set("value", field.getValue()).toString());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void insertControls(
            Connection connection, String buildId, DocumentPlan document,
            JsonNode root, Counters counters) throws Exception {
        JsonNode html = array(root, "html_objects");
        Map<String, JsonNode> byId = new HashMap<>();
        Map<String, List<JsonNode>> children = new HashMap<>();
        for (JsonNode node : html) {
            String id = requiredText(node, "id");
            byId.put(id, node);
            String parent = text(node, "parent_id");
            if (parent != null) children.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(node);
        }
        try (PreparedStatement control = connection.prepareStatement("""
                INSERT INTO ref_input_control(
                    control_pk, build_id, object_pk, original_control_id, control_type,
                    accepts_input, input_name, input_value_json, friendly_id,
                    option_signature, raw_control_json)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)""");
             PreparedStatement option = connection.prepareStatement("""
                INSERT INTO ref_input_option(
                    option_pk, build_id, control_pk, option_position,
                    option_text, option_value, raw_option_json)
                VALUES(?,?,?,?,?,?,?)""")) {
            int cp = 0;
            int op = 0;
            for (JsonNode node : html) {
                String tag = text(node, "tag");
                if (!("input".equals(tag) || "select".equals(tag))) continue;
                JsonNode attributes = node.path("attributes");
                long controlPk = ++counters.controlPk;
                String nodeId = requiredText(node, "id");
                long anchorPk = nearestCellObjectPk(document, node, byId);
                List<JsonNode> options = "select".equals(tag)
                        ? descendantOptions(nodeId, children) : List.of();
                List<String> optionValues = new ArrayList<>();
                for (JsonNode row : options) {
                    optionValues.add(first(text(row.path("attributes"), "value"), nodeText(row, children)));
                }
                String controlType = controlType(tag, attributes);
                int p = 1;
                control.setLong(p++, controlPk);
                control.setString(p++, buildId);
                control.setLong(p++, anchorPk);
                setString(control, p++, text(attributes, "id"));
                control.setString(p++, controlType);
                control.setInt(p++, 1);
                setString(control, p++, first(text(attributes, "name"), text(attributes, "data-name")));
                setString(control, p++, inputValueJson(tag, attributes));
                setString(control, p++, first(text(attributes, "data-friendly-id"), text(attributes, "aria-label")));
                setString(control, p++, options.isEmpty() ? null : sha256Text(String.join("\u001f", optionValues)));
                control.setString(p, MAPPER.writeValueAsString(node));
                control.addBatch();
                counters.controls++;
                if (++cp == BATCH_SIZE) { control.executeBatch(); cp = 0; }

                int position = 0;
                for (JsonNode optionNode : options) {
                    JsonNode optionAttributes = optionNode.path("attributes");
                    p = 1;
                    option.setLong(p++, ++counters.optionPk);
                    option.setString(p++, buildId);
                    option.setLong(p++, controlPk);
                    option.setInt(p++, position++);
                    setString(option, p++, nodeText(optionNode, children));
                    setString(option, p++, text(optionAttributes, "value"));
                    option.setString(p, MAPPER.writeValueAsString(optionNode));
                    option.addBatch();
                    counters.options++;
                    if (++op == BATCH_SIZE) {
                        if (cp > 0) { control.executeBatch(); cp = 0; }
                        option.executeBatch();
                        op = 0;
                    }
                }
            }
            if (cp > 0) control.executeBatch();
            if (op > 0) option.executeBatch();
        }
    }

    private static void insertComments(
            Connection connection, String buildId, DocumentPlan document,
            JsonNode root, Counters counters) throws Exception {
        Map<String, Long> canonical = canonicalIdMap(document, array(root, "objects"));
        try (PreparedStatement comment = connection.prepareStatement("""
                INSERT INTO ref_comment(
                    comment_pk, build_id, document_id, canonical_comment_id, word_comment_id,
                    author, functional_type, comment_date, comment_text, matched_rule_id,
                    matched_rule_name, match_confidence, match_strategy, confidence_band,
                    raw_comment_json)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""");
             PreparedStatement anchor = connection.prepareStatement("""
                INSERT INTO ref_comment_anchor(
                    comment_anchor_pk, build_id, comment_pk, anchor_position,
                    anchor_type, anchor_source, container_object_pk, start_object_pk,
                    end_object_pk, most_specific_object_pk, selected_text, raw_anchor_json)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?)""")) {
            int commentsPending = 0;
            int anchorsPending = 0;
            for (JsonNode row : array(root, "comments")) {
                long commentPk = ++counters.commentPk;
                int p = 1;
                comment.setLong(p++, commentPk);
                comment.setString(p++, buildId);
                comment.setLong(p++, document.documentId);
                comment.setString(p++, requiredText(row, "id"));
                setString(comment, p++, text(row, "word_comment_id"));
                setString(comment, p++, text(row, "author"));
                setString(comment, p++, text(row, "functional_type"));
                setString(comment, p++, text(row, "date"));
                setString(comment, p++, text(row, "text"));
                setString(comment, p++, text(row, "matched_rule_id"));
                setString(comment, p++, text(row, "matched_rule_name"));
                setDouble(comment, p++, doubleValue(row, "match_confidence"));
                setString(comment, p++, text(row, "match_strategy"));
                setString(comment, p++, text(row, "confidence_band"));
                comment.setString(p, MAPPER.writeValueAsString(row));
                comment.addBatch();
                counters.comments++;
                if (++commentsPending == BATCH_SIZE) { comment.executeBatch(); commentsPending = 0; }

                JsonNode anchors = array(row, "anchors");
                for (int i = 0; i < anchors.size(); i++) {
                    JsonNode a = anchors.get(i);
                    p = 1;
                    anchor.setLong(p++, ++counters.commentAnchorPk);
                    anchor.setString(p++, buildId);
                    anchor.setLong(p++, commentPk);
                    anchor.setInt(p++, i);
                    setString(anchor, p++, text(a, "anchor_type"));
                    setString(anchor, p++, text(a, "anchor_source"));
                    setLong(anchor, p++, canonical.get(text(a, "container_object_id")));
                    setLong(anchor, p++, canonical.get(text(a, "start_run_id")));
                    setLong(anchor, p++, canonical.get(text(a, "end_run_id")));
                    setLong(anchor, p++, canonical.get(text(a, "most_specific_object_id")));
                    setString(anchor, p++, text(a, "selected_text"));
                    anchor.setString(p, MAPPER.writeValueAsString(a));
                    anchor.addBatch();
                    counters.commentAnchors++;
                    if (++anchorsPending == BATCH_SIZE) {
                        if (commentsPending > 0) { comment.executeBatch(); commentsPending = 0; }
                        anchor.executeBatch();
                        anchorsPending = 0;
                    }
                }
            }
            if (commentsPending > 0) comment.executeBatch();
            if (anchorsPending > 0) anchor.executeBatch();
        }
    }

    private static void insertRelationships(
            Connection connection, String buildId, DocumentPlan document, JsonNode root,
            BuildPlan plan, Counters counters) throws Exception {
        JsonNode canonicalObjects = array(root, "objects");
        Map<String, Long> canonicalIds = canonicalIdMap(document, canonicalObjects);
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_object_relationship(
                    build_id, document_id, source_object_pk, target_object_pk,
                    relationship_type, target_landlord_uri, target_original_object_id,
                    resolution_status, resolution_reason, sequence_index, raw_relationship_json)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)""")) {
            int pending = 0;
            int sequence = 0;
            for (int i = 0; i < canonicalObjects.size(); i++) {
                JsonNode object = canonicalObjects.get(i);
                String cmsId = text(object.path("html_enrichment"), "cms_id");
                if (cmsId != null) {
                    Long targetPk = plan.htmlCmsObject.get(cmsKey(document.landlordUri, cmsId));
                    if (targetPk != null) {
                        addRelationship(statement, buildId, document.documentId,
                                document.canonicalStartPk + i, targetPk,
                                "CANONICAL_HTML_ALIGNMENT", document.landlordUri, cmsId,
                                "RESOLVED", "canonical object aligned to exact HTML CMS id",
                                sequence++, object.path("html_enrichment"));
                        counters.relationships++;
                        if (++pending == BATCH_SIZE) { statement.executeBatch(); pending = 0; }
                    }
                }
                JsonNode crossReferences = object.path("html_enrichment").path("cross_references");
                if (crossReferences.isArray()) {
                    for (JsonNode cross : crossReferences) {
                        String target = cross.isTextual() ? cross.asText() : first(
                                text(cross, "target"), text(cross, "uri"), text(cross, "href"));
                        addRelationship(statement, buildId, document.documentId,
                                document.canonicalStartPk + i, null, "EXTERNAL_REFERENCE",
                                null, target, "EXTERNAL", "reference retained verbatim",
                                sequence++, cross);
                        counters.relationships++;
                        if (++pending == BATCH_SIZE) { statement.executeBatch(); pending = 0; }
                    }
                }
            }
            for (JsonNode relationship : array(root, "relationships")) {
                Long sourcePk = canonicalIds.get(first(text(relationship, "source_object_id"),
                        text(relationship, "source_id")));
                String targetId = first(text(relationship, "target_object_id"),
                        text(relationship, "target_id"));
                String landlord = first(text(relationship, "target_landlord_uri"),
                        text(relationship, "landlord"), document.landlordUri);
                Long targetPk = targetId == null ? null : firstNonNull(
                        plan.canonicalCmsObject.get(cmsKey(landlord, targetId)),
                        plan.htmlCmsObject.get(cmsKey(landlord, targetId)));
                addRelationship(statement, buildId, document.documentId, sourcePk, targetPk,
                        first(text(relationship, "relationship_type"), text(relationship, "type"), "SOURCE_RELATIONSHIP"),
                        landlord, targetId, targetPk == null ? "UNRESOLVED" : "RESOLVED",
                        targetPk == null ? "target not found in reference corpus" : "target matched by landlord and CMS id",
                        sequence++, relationship);
                counters.relationships++;
                if (++pending == BATCH_SIZE) { statement.executeBatch(); pending = 0; }
            }
            if (pending > 0) statement.executeBatch();
        }
    }

    private static void addRelationship(
            PreparedStatement statement, String buildId, long documentId,
            Long sourcePk, Long targetPk, String type, String landlord, String originalId,
            String status, String reason, int sequence, JsonNode raw) throws Exception {
        int p = 1;
        statement.setString(p++, buildId);
        statement.setLong(p++, documentId);
        setLong(statement, p++, sourcePk);
        setLong(statement, p++, targetPk);
        statement.setString(p++, type);
        setString(statement, p++, landlord);
        setString(statement, p++, originalId);
        statement.setString(p++, status);
        setString(statement, p++, reason);
        statement.setInt(p++, sequence);
        statement.setString(p, MAPPER.writeValueAsString(raw));
        statement.addBatch();
    }

    private static void insertRules(
            Connection connection, String buildId, DocumentPlan document, JsonNode root,
            BuildPlan plan, Counters counters) throws Exception {
        try (PreparedStatement ruleStatement = connection.prepareStatement("""
                INSERT INTO ref_rule_instance(
                    rule_instance_pk, build_id, document_id, rule_id, category_id,
                    rule_name, description_text, source_rule_instance_id, provenance,
                    source_confidence, source_comment_id, source_word_comment_id, raw_rule_json)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)""");
             PreparedStatement groupStatement = connection.prepareStatement("""
                INSERT INTO ref_rule_parameter_group(
                    group_pk, build_id, rule_instance_pk, group_position, group_name,
                    type_hint, can_repeat, min_occurrences, raw_group_json)
                VALUES(?,?,?,?,?,?,?,?,?)""");
             PreparedStatement parameterStatement = connection.prepareStatement("""
                INSERT INTO ref_rule_parameter(
                    parameter_pk, build_id, group_pk, parameter_position, repetition_index,
                    parameter_name, type_hint, parameter_type_json, parameter_role,
                    can_be_null, accepts_input, input_type, input_value_json,
                    referenced_landlord_uri, referenced_original_object_id,
                    referenced_object_pk, resolution_status, resolution_reason,
                    raw_parameter_json, referenced_document_id, referenced_form_uri)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""")) {
            int rp = 0;
            int gp = 0;
            int pp = 0;
            for (JsonNode rule : array(root, "ground_truth_rules")) {
                long rulePk = ++counters.rulePk;
                int p = 1;
                ruleStatement.setLong(p++, rulePk);
                ruleStatement.setString(p++, buildId);
                ruleStatement.setLong(p++, document.documentId);
                ruleStatement.setString(p++, requiredText(rule, "ruleId"));
                setString(ruleStatement, p++, text(rule, "categoryId"));
                setString(ruleStatement, p++, text(rule, "humanReadableName"));
                setString(ruleStatement, p++, text(rule, "descriptionText"));
                ruleStatement.setString(p++, requiredText(rule, "ruleInstanceId"));
                ruleStatement.setString(p++, "HUMAN_GROUND_TRUTH");
                setDouble(ruleStatement, p++, doubleValue(rule, "sourceConfidence"));
                setString(ruleStatement, p++, first(text(rule, "sourceCommentId"), text(rule, "commentId")));
                setString(ruleStatement, p++, first(text(rule, "sourceWordCommentId"), text(rule, "wordCommentId")));
                ruleStatement.setString(p, MAPPER.writeValueAsString(rule));
                ruleStatement.addBatch();
                counters.rules++;
                if (++rp == BATCH_SIZE) { ruleStatement.executeBatch(); rp = 0; }

                JsonNode groups = array(rule, "parameterGroups");
                for (int groupIndex = 0; groupIndex < groups.size(); groupIndex++) {
                    JsonNode group = groups.get(groupIndex);
                    long groupPk = ++counters.groupPk;
                    p = 1;
                    groupStatement.setLong(p++, groupPk);
                    groupStatement.setString(p++, buildId);
                    groupStatement.setLong(p++, rulePk);
                    groupStatement.setInt(p++, groupIndex);
                    setString(groupStatement, p++, text(group, "name"));
                    setString(groupStatement, p++, text(group, "typeHint"));
                    setBoolean(groupStatement, p++, boolValue(group, "canRepeat"));
                    setInteger(groupStatement, p++, intValue(group, "minOccurrences"));
                    groupStatement.setString(p, MAPPER.writeValueAsString(group));
                    groupStatement.addBatch();
                    counters.parameterGroups++;
                    if (++gp == BATCH_SIZE) {
                        if (rp > 0) { ruleStatement.executeBatch(); rp = 0; }
                        groupStatement.executeBatch();
                        gp = 0;
                    }

                    JsonNode parameters = array(group, "parameters");
                    for (int parameterIndex = 0; parameterIndex < parameters.size(); parameterIndex++) {
                        JsonNode parameter = parameters.get(parameterIndex);
                        JsonNode value = parameter.path("providedValue");
                        Resolution resolution = resolveParameter(document, value, plan);
                        p = 1;
                        parameterStatement.setLong(p++, ++counters.parameterPk);
                        parameterStatement.setString(p++, buildId);
                        parameterStatement.setLong(p++, groupPk);
                        parameterStatement.setInt(p++, parameterIndex);
                        setInteger(parameterStatement, p++, intValue(parameter, "groupRepeatIndex"));
                        setString(parameterStatement, p++, text(parameter, "parameterName"));
                        setString(parameterStatement, p++, text(parameter, "typeHint"));
                        setString(parameterStatement, p++, jsonOrNull(parameter.path("parameterType")));
                        setString(parameterStatement, p++, first(text(parameter, "humanReadableParameterName"),
                                text(parameter, "parameterName")));
                        setBoolean(parameterStatement, p++, boolValue(parameter, "canBeNull"));
                        setBoolean(parameterStatement, p++, boolValue(value, "acceptsInput"));
                        setString(parameterStatement, p++, text(value, "inputType"));
                        setString(parameterStatement, p++, jsonOrNull(value.path("inputValue")));
                        setString(parameterStatement, p++, text(value, "landlord"));
                        setString(parameterStatement, p++, text(value, "objectId"));
                        setLong(parameterStatement, p++, resolution.objectPk);
                        parameterStatement.setString(p++, resolution.status);
                        setString(parameterStatement, p++, resolution.reason);
                        parameterStatement.setString(p++, MAPPER.writeValueAsString(parameter));
                        setLong(parameterStatement, p++, resolution.documentId);
                        setString(parameterStatement, p, resolution.formUri);
                        parameterStatement.addBatch();
                        counters.parameters++;
                        if (text(value, "objectId") != null) {
                            counters.objectReferences++;
                            if (!resolution.resolved()) counters.unresolvedReferences++;
                        }
                        if (++pp == BATCH_SIZE) {
                            if (rp > 0) { ruleStatement.executeBatch(); rp = 0; }
                            if (gp > 0) { groupStatement.executeBatch(); gp = 0; }
                            parameterStatement.executeBatch();
                            pp = 0;
                        }
                    }
                }
            }
            if (rp > 0) ruleStatement.executeBatch();
            if (gp > 0) groupStatement.executeBatch();
            if (pp > 0) parameterStatement.executeBatch();
        }
    }

    private static Resolution resolveParameter(
            DocumentPlan sourceDocument, JsonNode value, BuildPlan plan) {
        if (!value.isObject() || text(value, "objectId") == null) {
            return new Resolution(null, null, null, "NOT_REFERENCE", "parameter has no objectId");
        }
        String type = text(value, "objectType");
        String objectId = text(value, "objectId");
        String landlord = text(value, "landlord");
        if ("kcForm".equals(type)) {
            DocumentPlan target = plan.documentByFormUri.get(objectId);
            return target == null
                    ? new Resolution(null, null, objectId, "EXTERNAL_UNRESOLVED",
                            "form URI is outside this historical reference corpus")
                    : new Resolution(null, target.documentId, target.formUri, "RESOLVED_DOCUMENT",
                            "kcForm matched exact form URI");
        }
        if ("targetForm".equals(type)) {
            DocumentPlan target = landlord == null ? null : plan.documentByLandlord.get(landlord);
            if (target == null) {
                for (DocumentPlan candidate : plan.documents) {
                    if (candidate.landlordUri != null && candidate.landlordUri.endsWith('/' + objectId)) {
                        target = candidate;
                        break;
                    }
                }
            }
            return target == null
                    ? new Resolution(null, null, null, "EXTERNAL_UNRESOLVED",
                            "target-form landlord is outside this historical reference corpus")
                    : new Resolution(null, target.documentId, target.formUri, "RESOLVED_DOCUMENT",
                            "targetForm matched landlord URI");
        }
        if (landlord == null) {
            return new Resolution(null, null, null, "UNRESOLVED_OBJECT",
                    "object reference has no landlord URI");
        }
        Long objectPk = "section".equals(type)
                ? plan.sectionObject.get(cmsKey(landlord, objectId))
                : firstNonNull(plan.canonicalCmsObject.get(cmsKey(landlord, objectId)),
                        plan.htmlCmsObject.get(cmsKey(landlord, objectId)));
        if (objectPk == null) {
            String status = plan.documentByLandlord.containsKey(landlord)
                    ? "UNRESOLVED_OBJECT" : "EXTERNAL_UNRESOLVED";
            String reason = plan.documentByLandlord.containsKey(landlord)
                    ? "object ID is absent from the referenced landlord's preserved objects"
                    : "landlord is outside this historical reference corpus";
            return new Resolution(null, null, null, status, reason);
        }
        return new Resolution(objectPk, null, null, "RESOLVED_OBJECT",
                "matched exact landlord URI and original CMS id");
    }

    private static void insertFormAssociations(
            Connection connection, String buildId, BuildPlan plan, Counters counters) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_form_association(
                    build_id, source_document_id, target_document_id, association_type,
                    source_landlord_uri, target_landlord_uri, source_object_id,
                    target_object_id, resolution_status, evidence_json)
                VALUES(?,?,?,?,?,?,?,?,?,?)""")) {
            for (DocumentPlan associate : plan.documents) {
                JsonNode root = MAPPER.readTree(associate.enrichedPath.toFile());
                JsonNode metadata = root.path("document").path("html_metadata_properties");
                if (!"Associate".equalsIgnoreCase(text(metadata, "taakc:workPaperType"))) continue;
                String formCellId = text(metadata, "taakc:formCellId");
                String sourceLandlord = null;
                String sourceObject = null;
                if (formCellId != null) {
                    int hash = formCellId.indexOf('#');
                    sourceLandlord = hash >= 0 ? formCellId.substring(0, hash) : formCellId;
                    sourceObject = hash >= 0 && hash + 1 < formCellId.length()
                            ? formCellId.substring(hash + 1) : null;
                }
                DocumentPlan source = sourceLandlord == null ? null : plan.documentByLandlord.get(sourceLandlord);
                int p = 1;
                statement.setString(p++, buildId);
                statement.setLong(p++, source == null ? associate.documentId : source.documentId);
                setLong(statement, p++, source == null ? null : associate.documentId);
                statement.setString(p++, "ASSOCIATE");
                setString(statement, p++, sourceLandlord);
                statement.setString(p++, associate.landlordUri);
                setString(statement, p++, sourceObject);
                statement.setNull(p++, java.sql.Types.VARCHAR);
                statement.setString(p++, source == null ? "UNRESOLVED" : "RESOLVED");
                statement.setString(p, MAPPER.writeValueAsString(metadata));
                statement.addBatch();
                counters.formAssociations++;
            }
            statement.executeBatch();
        }
    }

    private static void validateImportedBuild(
            Connection connection,
            SourceManifestModel.Manifest source,
            EnrichmentManifestModel.EnrichmentManifest enrichment,
            CompletenessManifestModel.AuditManifest completeness,
            BuildPlan plan,
            Counters counters) throws Exception {
        counters.catalogRules = count(connection, "ref_rule_catalog_snapshot", source.buildId);
        List<Validation> validations = new ArrayList<>();
        validations.add(new Validation("documents", plan.stats.documents,
                count(connection, "ref_document", source.buildId)));
        validations.add(new Validation("source_artifacts", plan.stats.sourceArtifacts,
                count(connection, "ref_source_artifact", source.buildId)));
        validations.add(new Validation("objects", plan.stats.objects,
                count(connection, "ref_document_object", source.buildId)));
        validations.add(new Validation("input_controls", plan.stats.controls,
                count(connection, "ref_input_control", source.buildId)));
        validations.add(new Validation("input_options", plan.stats.options,
                count(connection, "ref_input_option", source.buildId)));
        validations.add(new Validation("comments", plan.stats.comments,
                count(connection, "ref_comment", source.buildId)));
        validations.add(new Validation("comment_anchors", plan.stats.commentAnchors,
                count(connection, "ref_comment_anchor", source.buildId)));
        validations.add(new Validation("metadata_entries", plan.stats.metadataEntries,
                count(connection, "ref_metadata_entry", source.buildId)));
        validations.add(new Validation("rule_instances", plan.stats.rules,
                count(connection, "ref_rule_instance", source.buildId)));
        validations.add(new Validation("parameter_groups", plan.stats.parameterGroups,
                count(connection, "ref_rule_parameter_group", source.buildId)));
        validations.add(new Validation("parameters", plan.stats.parameters,
                count(connection, "ref_rule_parameter", source.buildId)));
        validations.add(new Validation("object_references", plan.stats.objectReferences,
                countWhere(connection, """
                    SELECT COUNT(*) FROM ref_rule_parameter
                    WHERE build_id = ? AND referenced_original_object_id IS NOT NULL""", source.buildId)));
        validations.add(new Validation("unresolved_references", completeness.unresolvedObjectReferences,
                countWhere(connection, """
                    SELECT COUNT(*) FROM ref_rule_parameter
                    WHERE build_id = ? AND referenced_original_object_id IS NOT NULL
                      AND resolution_status IN ('UNRESOLVED_OBJECT','EXTERNAL_UNRESOLVED')""", source.buildId)));
        validations.add(new Validation("catalog_rules", plan.stats.catalogRules,
                count(connection, "ref_rule_catalog_snapshot", source.buildId)));
        validations.add(new Validation("enrichment_documents", enrichment.enrichedDocuments,
                count(connection, "ref_document", source.buildId)));

        for (Validation validation : validations) {
            require(validation.expected == validation.actual,
                    "Validation failed for " + validation.name + ": expected "
                            + validation.expected + ", actual " + validation.actual);
        }

        long perDocumentErrors = 0;
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT d.document_id, d.object_count, d.rule_count,
                       (SELECT COUNT(*) FROM ref_document_object o
                        WHERE o.build_id=d.build_id AND o.document_id=d.document_id),
                       (SELECT COUNT(*) FROM ref_rule_instance r
                        WHERE r.build_id=d.build_id AND r.document_id=d.document_id)
                FROM ref_document d WHERE d.build_id=?""")) {
            statement.setString(1, source.buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    if (rows.getLong(2) != rows.getLong(4) || rows.getLong(3) != rows.getLong(5)) {
                        perDocumentErrors++;
                    }
                }
            }
        }
        require(perDocumentErrors == 0, "Per-document object/rule count mismatches: " + perDocumentErrors);
        validations.add(new Validation("per_document_counts", 0, perDocumentErrors));

        long foreignKeyErrors = 0;
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("PRAGMA foreign_key_check")) {
            while (rows.next()) foreignKeyErrors++;
        }
        require(foreignKeyErrors == 0, "Foreign-key violations after reference import: " + foreignKeyErrors);
        validations.add(new Validation("foreign_key_check", 0, foreignKeyErrors));

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_build_validation(
                    build_id, validation_name, status, expected_count,
                    actual_count, detail_text, evidence_path, evidence_sha256)
                VALUES(?,?,?,?,?,?,?,?)""")) {
            for (Validation validation : validations) {
                statement.setString(1, source.buildId);
                statement.setString(2, validation.name);
                statement.setString(3, "PASSED");
                statement.setLong(4, validation.expected);
                statement.setLong(5, validation.actual);
                statement.setString(6, "Transactional import gate passed");
                statement.setString(7, plan.completenessManifestPath.toString());
                statement.setString(8, sha256(plan.completenessManifestPath));
                statement.addBatch();
                counters.validationRows++;
            }
            statement.executeBatch();
        }
    }

    private static ImportStats readActualStats(Connection connection, String buildId) throws Exception {
        ImportStats result = new ImportStats();
        result.documents = count(connection, "ref_document", buildId);
        result.sourceArtifacts = count(connection, "ref_source_artifact", buildId);
        result.objects = count(connection, "ref_document_object", buildId);
        result.canonicalObjects = countWhere(connection,
                "SELECT COUNT(*) FROM ref_document_object WHERE build_id=? AND source_layer='CANONICAL'", buildId);
        result.htmlObjects = countWhere(connection,
                "SELECT COUNT(*) FROM ref_document_object WHERE build_id=? AND source_layer='HTML'", buildId);
        result.syntheticSections = countWhere(connection,
                "SELECT COUNT(*) FROM ref_document_object WHERE build_id=? AND source_layer='SYNTHETIC_SECTION'", buildId);
        result.controls = count(connection, "ref_input_control", buildId);
        result.options = count(connection, "ref_input_option", buildId);
        result.comments = count(connection, "ref_comment", buildId);
        result.commentAnchors = count(connection, "ref_comment_anchor", buildId);
        result.metadataEntries = count(connection, "ref_metadata_entry", buildId);
        result.rules = count(connection, "ref_rule_instance", buildId);
        result.parameterGroups = count(connection, "ref_rule_parameter_group", buildId);
        result.parameters = count(connection, "ref_rule_parameter", buildId);
        result.catalogRules = count(connection, "ref_rule_catalog_snapshot", buildId);
        result.objectReferences = countWhere(connection, """
                SELECT COUNT(*) FROM ref_rule_parameter
                WHERE build_id=? AND referenced_original_object_id IS NOT NULL""", buildId);
        result.unresolvedReferences = countWhere(connection, """
                SELECT COUNT(*) FROM ref_rule_parameter
                WHERE build_id=? AND referenced_original_object_id IS NOT NULL
                  AND resolution_status IN ('UNRESOLVED_OBJECT','EXTERNAL_UNRESOLVED')""", buildId);
        return result;
    }

    private static long count(Connection connection, String table, String buildId) throws SQLException {
        require(table.matches("[A-Za-z0-9_]+"), "Unsafe table name: " + table);
        return countWhere(connection, "SELECT COUNT(*) FROM " + table + " WHERE build_id=?", buildId);
    }

    private static long countWhere(Connection connection, String sql, String buildId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, buildId);
            try (ResultSet row = statement.executeQuery()) {
                return row.next() ? row.getLong(1) : 0;
            }
        }
    }

    private static boolean exists(Connection connection, String sql, String value) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, value);
            try (ResultSet row = statement.executeQuery()) { return row.next(); }
        }
    }

    private static Map<String, Coordinates> coordinateCanonical(JsonNode objects) {
        Map<String, Coordinates> result = new HashMap<>();
        Map<String, JsonNode> byId = new LinkedHashMap<>();
        for (JsonNode object : objects) byId.put(requiredText(object, "id"), object);

        int tableCounter = 0;
        for (JsonNode object : objects) {
            String id = text(object, "id");
            String type = first(text(object, "type"), "").toLowerCase(Locale.ROOT);
            if ("table".equals(type)) result.put(id, new Coordinates(++tableCounter, null, null));
        }
        Map<String, Integer> rowCounters = new HashMap<>();
        for (JsonNode object : objects) {
            String type = first(text(object, "type"), "").toLowerCase(Locale.ROOT);
            if (!("tablerow".equals(type) || "table_row".equals(type))) continue;
            String parentId = text(object, "parent_id");
            Coordinates table = result.get(parentId);
            require(table != null && table.table != null,
                    "Canonical table row parent is not a table: " + text(object, "id"));
            int row = rowCounters.merge(parentId, 1, Integer::sum);
            result.put(requiredText(object, "id"), new Coordinates(table.table, row, null));
        }
        Map<String, Integer> cellCounters = new HashMap<>();
        for (JsonNode object : objects) {
            String type = first(text(object, "type"), "").toLowerCase(Locale.ROOT);
            if (!("tablecell".equals(type) || "table_cell".equals(type))) continue;
            String parentId = text(object, "parent_id");
            Coordinates row = result.get(parentId);
            require(row != null && row.table != null && row.row != null,
                    "Canonical table cell parent is not a row: " + text(object, "id"));
            int cell = cellCounters.merge(parentId, 1, Integer::sum);
            result.put(requiredText(object, "id"), new Coordinates(row.table, row.row, cell));
        }
        for (JsonNode object : objects) {
            resolveCanonicalCoordinate(requiredText(object, "id"), byId, result, new LinkedHashSet<>());
        }
        return result;
    }

    private static Coordinates resolveCanonicalCoordinate(
            String id, Map<String, JsonNode> byId, Map<String, Coordinates> coordinates,
            Set<String> visiting) {
        Coordinates known = coordinates.get(id);
        if (known != null) return known;
        require(visiting.add(id), "Cycle in canonical parent graph at " + id);
        JsonNode object = byId.get(id);
        require(object != null, "Missing canonical object " + id);
        String parentId = text(object, "parent_id");
        Coordinates result = parentId == null
                ? new Coordinates(null, null, null)
                : resolveCanonicalCoordinate(parentId, byId, coordinates, visiting);
        visiting.remove(id);
        coordinates.put(id, result);
        return result;
    }

    private static int addAttributes(
            PreparedStatement statement, String buildId, long objectPk,
            JsonNode attributes, String sourceLayer) throws Exception {
        if (!attributes.isObject()) return 0;
        int sequence = 0;
        var fields = attributes.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            statement.setString(1, buildId);
            statement.setLong(2, objectPk);
            statement.setString(3, field.getKey());
            setString(statement, 4, scalarText(field.getValue()));
            statement.setString(5, sourceLayer);
            statement.setInt(6, sequence++);
            statement.setString(7, MAPPER.writeValueAsString(field.getValue()));
            statement.addBatch();
        }
        return sequence;
    }

    private static int attributeCount(JsonNode node) {
        return node.isObject() ? node.size() : 0;
    }

    private static Map<String, Long> canonicalIdMap(DocumentPlan document, JsonNode objects) {
        Map<String, Long> result = new HashMap<>();
        for (int i = 0; i < objects.size(); i++) {
            result.put(requiredText(objects.get(i), "id"), document.canonicalStartPk + i);
        }
        return result;
    }

    private static long nearestCellObjectPk(
            DocumentPlan document, JsonNode node, Map<String, JsonNode> byId) {
        JsonNode cursor = node;
        while (cursor != null) {
            String tag = text(cursor, "tag");
            if ("td".equals(tag) || "th".equals(tag)) {
                int order = cursor.path("document_order").asInt();
                require(order > 0, "HTML cell lacks document_order in " + document.code);
                return document.htmlStartPk + order - 1;
            }
            cursor = byId.get(text(cursor, "parent_id"));
        }
        int order = node.path("document_order").asInt();
        require(order > 0, "HTML control lacks document_order in " + document.code);
        return document.htmlStartPk + order - 1;
    }

    private static List<JsonNode> descendantOptions(
            String rootId, Map<String, List<JsonNode>> children) {
        List<JsonNode> result = new ArrayList<>();
        collectOptions(rootId, children, result);
        return result;
    }

    private static void collectOptions(
            String parent, Map<String, List<JsonNode>> children, List<JsonNode> result) {
        for (JsonNode child : children.getOrDefault(parent, List.of())) {
            if ("option".equals(text(child, "tag"))) result.add(child);
            collectOptions(text(child, "id"), children, result);
        }
    }

    private static String nodeText(JsonNode node, Map<String, List<JsonNode>> children) {
        StringBuilder result = new StringBuilder();
        collectNodeText(node, children, result);
        return normalize(result.toString());
    }

    private static void collectNodeText(
            JsonNode node, Map<String, List<JsonNode>> children, StringBuilder target) {
        String value = text(node, "node_value");
        if (value != null) target.append(value);
        for (JsonNode child : children.getOrDefault(text(node, "id"), List.of())) {
            collectNodeText(child, children, target);
        }
    }

    private static String controlType(String tag, JsonNode attributes) {
        if ("select".equals(tag)) {
            return attributes.has("multiple") || "true".equalsIgnoreCase(text(attributes, "data-multiple"))
                    ? "multiSelect" : "singleSelect";
        }
        String type = first(text(attributes, "type"), "text");
        if (attributes.has("data-target")) return "target";
        String css = first(text(attributes, "class"), "").toLowerCase(Locale.ROOT);
        if (attributes.has("data-signoff") || css.contains("sign-off") || css.contains("signoff")) return "signoff";
        return type;
    }

    private static String inputValueJson(String tag, JsonNode attributes) throws Exception {
        String value = text(attributes, "value");
        if (value == null) return null;
        return MAPPER.writeValueAsString(value);
    }

    private static TreeSet<String> collectSectionIds(JsonNode root) {
        TreeSet<String> result = new TreeSet<>();
        JsonNode annotations = root.path("document").path("section_annotations");
        if (annotations.isArray()) {
            for (JsonNode pair : annotations) {
                if (pair.isArray() && !pair.isEmpty()) collectUuidTokens(pair.get(0).asText(), result);
            }
        }
        for (JsonNode object : array(root, "objects")) {
            collectUuidTokens(text(object.path("html_enrichment"), "section_part_id"), result);
            collectUuidTokens(text(object.path("html_enrichment").path("raw_attributes"),
                    "data-section-part-id"), result);
        }
        for (JsonNode object : array(root, "html_objects")) {
            collectUuidTokens(text(object.path("attributes"), "data-section-part-id"), result);
        }
        return result;
    }

    private static void collectUuidTokens(String value, Set<String> target) {
        if (value == null) return;
        Matcher matcher = UUID.matcher(value);
        while (matcher.find()) target.add(matcher.group().toLowerCase(Locale.ROOT));
    }

    private static String family(String code) {
        int separator = code.indexOf('-');
        return (separator > 0 ? code.substring(0, separator) : code).toUpperCase(Locale.ROOT);
    }

    private static String key(String title, String code) {
        return title + "\u001f" + code;
    }

    private static String cmsKey(String landlord, String objectId) {
        return landlord + "\u001f" + objectId;
    }

    private static void putUnique(Map<String, Long> target, String key, long value) {
        // A few source HTML documents legitimately repeat the same CMS id on more than one raw
        // node. Preserve every raw node, but retain the first occurrence as the deterministic
        // lookup representative. Rule parameters still prefer a canonical object when available.
        target.putIfAbsent(key, value);
    }

    private static String planRelative(Path root, Path file) {
        return root.relativize(file).toString().replace('\\', '/');
    }

    private static String pathKey(Path path) {
        return path.toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
    }

    private static JsonNode array(JsonNode parent, String field) {
        JsonNode value = parent.path(field);
        return value.isArray() ? value : MAPPER.createArrayNode();
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.isObject()) return null;
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || value.isMissingNode()) return null;
        String result = value.isTextual() ? value.asText() : value.asText(null);
        return result == null || result.isBlank() ? null : result;
    }

    private static String requiredText(JsonNode node, String field) {
        String value = text(node, field);
        require(value != null, "Missing required JSON field: " + field);
        return value;
    }

    private static String scalarText(JsonNode value) throws Exception {
        if (value == null || value.isNull() || value.isMissingNode()) return null;
        return value.isValueNode() ? value.asText() : MAPPER.writeValueAsString(value);
    }

    private static String jsonOrNull(JsonNode value) throws Exception {
        return value == null || value.isNull() || value.isMissingNode()
                ? null : MAPPER.writeValueAsString(value);
    }

    private static Integer intValue(JsonNode node, String... fields) {
        if (node == null || !node.isObject()) return null;
        for (String field : fields) {
            JsonNode value = node.get(field);
            if (value != null && value.isNumber()) return value.asInt();
            if (value != null && value.isTextual()) {
                try { return Integer.valueOf(value.asText()); } catch (NumberFormatException ignored) {}
            }
        }
        JsonNode properties = node.path("properties");
        if (properties.isObject()) {
            for (String field : fields) {
                JsonNode value = properties.get(field);
                if (value != null && value.isNumber()) return value.asInt();
                if (value != null && value.isTextual()) {
                    try { return Integer.valueOf(value.asText()); } catch (NumberFormatException ignored) {}
                }
            }
        }
        return null;
    }

    private static Boolean boolValue(JsonNode node, String field) {
        if (node == null || !node.isObject()) return null;
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return null;
        if (value.isBoolean()) return value.asBoolean();
        if (value.isTextual()) return Boolean.valueOf(value.asText());
        return null;
    }

    private static Double doubleValue(JsonNode node, String field) {
        if (node == null || !node.isObject()) return null;
        JsonNode value = node.get(field);
        return value != null && value.isNumber() ? value.asDouble() : null;
    }

    private static String normalize(String value) {
        if (value == null) return null;
        String normalized = value.replaceAll("\\s+", " ").trim();
        return normalized.isEmpty() ? null : normalized;
    }

    @SafeVarargs
    private static <T> T firstNonNull(T... values) {
        for (T value : values) if (value != null) return value;
        return null;
    }

    private static String first(String... values) {
        for (String value : values) if (value != null) return value;
        return null;
    }

    private static void setString(PreparedStatement statement, int index, String value) throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.VARCHAR);
        else statement.setString(index, value);
    }

    private static void setLong(PreparedStatement statement, int index, Long value) throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.INTEGER);
        else statement.setLong(index, value);
    }

    private static void setInteger(PreparedStatement statement, int index, Integer value) throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.INTEGER);
        else statement.setInt(index, value);
    }

    private static void setBoolean(PreparedStatement statement, int index, Boolean value) throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.INTEGER);
        else statement.setInt(index, value ? 1 : 0);
    }

    private static void setDouble(PreparedStatement statement, int index, Double value) throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.REAL);
        else statement.setDouble(index, value);
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) if (read > 0) digest.update(buffer, 0, read);
        }
        return hex(digest.digest());
    }

    private static String sha256Text(String value) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return hex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) result.append(String.format("%02x", b));
        return result.toString();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private static String renderReport(ImportManifest row) {
        return """
                # Historical reference corpus import

                - Build: `%s`
                - Status: **%s**
                - Started: %s
                - Completed: %s
                - Database: `%s`
                - Database SHA-256: `%s`

                ## Imported graph

                | Record type | Expected | Actual |
                |---|---:|---:|
                | Documents | %,d | %,d |
                | Source artifacts | %,d | %,d |
                | Objects | %,d | %,d |
                | Canonical objects | %,d | %,d |
                | Raw HTML objects | %,d | %,d |
                | Synthetic section anchors | %,d | %,d |
                | Input controls | %,d | %,d |
                | Input options | %,d | %,d |
                | Comments | %,d | %,d |
                | Comment anchors | %,d | %,d |
                | Metadata entries | %,d | %,d |
                | Human rule instances | %,d | %,d |
                | Parameter groups | %,d | %,d |
                | Parameters | %,d | %,d |
                | Object references | %,d | %,d |
                | Explicit unresolved references | %,d | %,d |

                The complete build was committed in one SQLite transaction. Aggregate counts,
                per-document object/rule counts, and `PRAGMA foreign_key_check` all passed before
                commit. The build remains `STAGING`; Step 11.5 does not publish or activate it.

                Additional rows: %,d rule-catalog snapshots, %,d object attributes, %,d object
                relationships, %,d form associations, and %,d validation records.
                """.formatted(
                row.buildId, row.status, row.startedAt, row.completedAt,
                row.databasePath, row.databaseSha256,
                row.expected.documents, row.actual.documents,
                row.expected.sourceArtifacts, row.actual.sourceArtifacts,
                row.expected.objects, row.actual.objects,
                row.expected.canonicalObjects, row.actual.canonicalObjects,
                row.expected.htmlObjects, row.actual.htmlObjects,
                row.expected.syntheticSections, row.actual.syntheticSections,
                row.expected.controls, row.actual.controls,
                row.expected.options, row.actual.options,
                row.expected.comments, row.actual.comments,
                row.expected.commentAnchors, row.actual.commentAnchors,
                row.expected.metadataEntries, row.actual.metadataEntries,
                row.expected.rules, row.actual.rules,
                row.expected.parameterGroups, row.actual.parameterGroups,
                row.expected.parameters, row.actual.parameters,
                row.expected.objectReferences, row.actual.objectReferences,
                row.expected.unresolvedReferences, row.actual.unresolvedReferences,
                row.catalogRules, row.objectAttributes, row.relationships,
                row.formAssociations, row.validationRows);
    }

    private record Coordinates(Integer table, Integer row, Integer cell) {}
    private record Validation(String name, long expected, long actual) {}
    private record Resolution(Long objectPk, Long documentId, String formUri,
                              String status, String reason) {
        boolean resolved() { return status.startsWith("RESOLVED"); }
    }

    private static final class Counters {
        long controlPk;
        long optionPk;
        long commentPk;
        long commentAnchorPk;
        long rulePk;
        long groupPk;
        long parameterPk;
        long controls;
        long options;
        long comments;
        long commentAnchors;
        long rules;
        long parameterGroups;
        long parameters;
        long objectReferences;
        long unresolvedReferences;
        long objectAttributes;
        long relationships;
        long formAssociations;
        long catalogRules;
        long validationRows;
    }

    private static final class BuildPlan {
        Path sourceManifestPath;
        Path enrichmentManifestPath;
        Path completenessManifestPath;
        Path ruleCatalogPath;
        Path artifactRoot;
        long expectedRules;
        long nextObjectPk;
        ImportStats stats = new ImportStats();
        List<DocumentPlan> documents = new ArrayList<>();
        Map<String, DocumentPlan> documentByLandlord = new LinkedHashMap<>();
        Map<String, DocumentPlan> documentByFormUri = new LinkedHashMap<>();
        Map<String, Long> canonicalCmsObject = new HashMap<>();
        Map<String, Long> htmlCmsObject = new HashMap<>();
        Map<String, Long> sectionObject = new HashMap<>();
    }

    private static final class DocumentPlan {
        long documentId;
        String title;
        String code;
        String family;
        String landlordUri;
        String formUri;
        String extractionMode;
        Path enrichedPath;
        String enrichedRelativePath;
        String enrichedSha256;
        SourceManifestModel.Artifact htmlArtifact;
        SourceManifestModel.Artifact wordArtifact;
        long canonicalStartPk;
        int canonicalCount;
        long htmlStartPk;
        int htmlCount;
        long sectionStartPk;
        List<String> sectionIds = new ArrayList<>();
    }

    public static final class ImportStats {
        public long documents;
        public long sourceArtifacts;
        public long objects;
        public long canonicalObjects;
        public long htmlObjects;
        public long syntheticSections;
        public long controls;
        public long options;
        public long comments;
        public long commentAnchors;
        public long metadataEntries;
        public long rules;
        public long parameterGroups;
        public long parameters;
        public long objectReferences;
        public long unresolvedReferences;
        public long catalogRules;

        ImportStats copy() {
            ImportStats row = new ImportStats();
            row.documents = documents;
            row.sourceArtifacts = sourceArtifacts;
            row.objects = objects;
            row.canonicalObjects = canonicalObjects;
            row.htmlObjects = htmlObjects;
            row.syntheticSections = syntheticSections;
            row.controls = controls;
            row.options = options;
            row.comments = comments;
            row.commentAnchors = commentAnchors;
            row.metadataEntries = metadataEntries;
            row.rules = rules;
            row.parameterGroups = parameterGroups;
            row.parameters = parameters;
            row.objectReferences = objectReferences;
            row.unresolvedReferences = unresolvedReferences;
            row.catalogRules = catalogRules;
            return row;
        }
    }

    public static final class ImportManifest {
        public String buildId;
        public String startedAt;
        public String completedAt;
        public String status;
        public String databasePath;
        public String databaseSha256;
        public ImportStats expected;
        public ImportStats actual;
        public long catalogRules;
        public long objectAttributes;
        public long relationships;
        public long formAssociations;
        public long validationRows;
        public long foreignKeyErrors;
    }

    private static final class Config {
        Path manifest;
        Path database;
        Path catalog;
        boolean help;

        static Config parse(String[] args) {
            Config result = new Config();
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--manifest" -> result.manifest = Path.of(requireArg(args, ++i, "--manifest"));
                    case "--db" -> result.database = Path.of(requireArg(args, ++i, "--db"));
                    case "--catalog" -> result.catalog = Path.of(requireArg(args, ++i, "--catalog"));
                    case "--help", "-h" -> result.help = true;
                    default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
                }
            }
            if (!result.help && (result.manifest == null || result.database == null || result.catalog == null)) {
                throw new IllegalArgumentException("--manifest, --db and --catalog are required");
            }
            return result;
        }

        private static String requireArg(String[] args, int index, String name) {
            if (index >= args.length) throw new IllegalArgumentException("Missing value for " + name);
            return args[index];
        }
    }
}
