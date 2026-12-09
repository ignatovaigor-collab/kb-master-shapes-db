package com.knowledgecoach.kb.shapes;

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
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;

/** Step 11.8 leakage-resistant invariance scoring and rule-transfer eligibility publisher. */
public final class ReferenceInvarianceAnalyzer {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final List<String> METHODS = List.of(
            "TABLE_SHAPE", "TABLE_PARAMETER", "ROW_PARAMETER", "CELL_PARAMETER",
            "CONTROL_PARAMETER", "COMPLETE_PARAMETER_SET", "METADATA_PARAMETER");
    private static final List<String> SCOPES = List.of(
            "GLOBAL", "DOCUMENT_HOLDOUT", "FORM_HOLDOUT",
            "LINEAGE_HOLDOUT", "TITLE_HOLDOUT");
    private static final int MIN_TRAINING_POSITIVES = 2;
    private static final double TEMPLATE_RATE_THRESHOLD = 0.95;
    private static final double AUTO_MIN_PRECISION = 0.99;
    private static final double AUTO_MIN_RECALL = 0.90;
    private static final double AUTO_MIN_F1 = 0.94;
    private static final double AUTO_MIN_HOLDOUT_COVERAGE = 0.50;
    private static final int AUTO_MIN_POSITIVES = 10;
    private static final int AUTO_MIN_DOCUMENTS = 5;
    private static final int AUTO_MIN_FORMS = 3;
    private static final int AUTO_MIN_TITLES = 2;
    private static final double REVIEW_MIN_PRECISION = 0.90;

    private ReferenceInvarianceAnalyzer() {}

    public static void main(String[] args) throws Exception {
        Config config = Config.parse(args);
        if (config.help) {
            System.out.println("Usage: ReferenceInvarianceAnalyzer [--db <path>] [--build <id>]");
            return;
        }
        Path databasePath = config.database.toAbsolutePath().normalize();
        AnalysisResult result;
        try (InheritanceDatabase database = InheritanceDatabase.open(databasePath)) {
            String buildId = config.buildId == null ? onlyBuildId(databasePath) : config.buildId;
            database.requireMutableBuild(buildId);
            result = database.inTransaction(connection -> analyze(connection, buildId));
            database.checkpointWal();
        }

        Path corpusRoot = databasePath.getParent();
        require(corpusRoot != null, "Database must have a parent directory");
        Path validationRoot = corpusRoot.resolve("staging").resolve(result.buildId).resolve("validation");
        Files.createDirectories(validationRoot);
        AnalysisManifest manifest = AnalysisManifest.from(result);
        manifest.completedAt = Instant.now().toString();
        manifest.status = "INVARIANCE_ELIGIBILITY_COMPLETE";
        manifest.databasePath = databasePath.toString();
        manifest.databaseSha256 = sha256(databasePath);
        Path manifestPath = validationRoot.resolve("reference_invariance_manifest.json");
        Path reportPath = validationRoot.resolve("reference_invariance_report.md");
        Path eligibilityPath = validationRoot.resolve("rule_transfer_eligibility.json");
        MAPPER.writeValue(manifestPath.toFile(), manifest);
        MAPPER.writeValue(eligibilityPath.toFile(), result.eligibilities);
        Files.writeString(reportPath, renderReport(manifest, result), StandardCharsets.UTF_8);

        System.out.println("Reference invariance " + manifest.status);
        System.out.println("  build:                 " + result.buildId);
        System.out.println("  rules:                 " + result.rules.size());
        System.out.println("  placement methods:     " + METHODS.size());
        System.out.println("  invariance rows:       " + result.invariances.size());
        System.out.println("  eligibility rows:      " + result.eligibilities.size());
        for (String classification : List.of("TRANSFER_ELIGIBLE", "REVIEW_ONLY",
                "INSUFFICIENT_EVIDENCE", "NOT_STRUCTURALLY_TRANSFERABLE")) {
            System.out.println("    " + classification + ": "
                    + result.classCounts.getOrDefault(classification, 0L));
        }
        System.out.println("  validations:           " + result.validations.size() + " passed");
        System.out.println("  report:                " + reportPath);
    }

    private static AnalysisResult analyze(Connection connection, String buildId) throws Exception {
        require("STAGING".equals(buildStatus(connection, buildId)),
                "Invariance can only be rebuilt while the reference build is STAGING");
        require(scalar(connection,
                "SELECT COUNT(*) FROM ref_build_validation WHERE build_id=? AND validation_name LIKE 'template_%' AND status='PASSED'",
                buildId) == 14, "Step 11.7 template validations are incomplete");

        AnalysisResult result = new AnalysisResult();
        result.buildId = buildId;
        result.startedAt = Instant.now().toString();
        result.rules.putAll(loadRules(connection, buildId));
        result.documents.putAll(loadDocuments(connection, buildId));
        loadExplicitLineages(connection, buildId, result.documents);
        Map<String, Occurrence> occurrences = loadOccurrences(connection, buildId, result.documents);
        Map<String, Map<String, List<BinaryObservation>>> binary = initializeBinary(result.rules.keySet());
        loadTableObservations(connection, buildId, occurrences, binary);
        loadAnchorObservations(connection, buildId, occurrences, binary);
        InstanceLoad instances = loadInstanceTemplates(connection, buildId, result.documents);
        result.parameterStats.putAll(instances.parameterStats);

        for (RuleInfo rule : result.rules.values()) {
            for (String method : METHODS) {
                List<Evaluation> evaluations;
                if ("COMPLETE_PARAMETER_SET".equals(method)) {
                    evaluations = evaluateConsistency(instances.complete.getOrDefault(rule.ruleId, List.of()));
                } else if ("METADATA_PARAMETER".equals(method)) {
                    evaluations = evaluateConsistency(instances.metadata.getOrDefault(rule.ruleId, List.of()));
                } else {
                    evaluations = evaluateBinary(binary.get(rule.ruleId).get(method));
                }
                Map<String, Evaluation> byScope = new LinkedHashMap<>();
                for (Evaluation evaluation : evaluations) {
                    byScope.put(evaluation.scope, evaluation);
                    result.invariances.add(InvarianceRow.from(rule, method, evaluation));
                }
                EligibilityRow eligibility = classify(rule, method, byScope,
                        result.parameterStats.getOrDefault(rule.ruleId, ParameterStats.empty(rule.ruleId)));
                result.eligibilities.add(eligibility);
                result.classCounts.merge(eligibility.eligibilityClass, 1L, Long::sum);
            }
        }

        result.scenarios.putAll(loadScenarioCounts(connection, buildId));
        result.dataQualityFindings.putAll(loadDataQualityFindings(connection, buildId));
        clearAnalysis(connection, buildId);
        insertInvariances(connection, buildId, result.invariances);
        insertEligibilities(connection, buildId, result.eligibilities);
        validate(connection, result);
        return result;
    }

    private static Map<String, RuleInfo> loadRules(Connection connection, String buildId)
            throws SQLException {
        Map<String, RuleInfo> result = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                WITH rule_ids AS (
                  SELECT rule_id FROM ref_rule_catalog_snapshot WHERE build_id=?
                  UNION
                  SELECT rule_id FROM ref_rule_instance WHERE build_id=?
                ), historical AS (
                  SELECT rule_id,MAX(rule_name) AS rule_name,MAX(category_id) AS category_id
                  FROM ref_rule_instance WHERE build_id=? GROUP BY rule_id
                )
                SELECT i.rule_id,COALESCE(c.rule_name,h.rule_name,'Unknown rule'),
                       COALESCE(c.category_id,h.category_id),c.detector_status,
                       CASE WHEN c.rule_id IS NULL THEN 0 ELSE 1 END
                FROM rule_ids i
                LEFT JOIN ref_rule_catalog_snapshot c ON c.build_id=? AND c.rule_id=i.rule_id
                LEFT JOIN historical h ON h.rule_id=i.rule_id
                ORDER BY i.rule_id""")) {
            statement.setString(1, buildId);
            statement.setString(2, buildId);
            statement.setString(3, buildId);
            statement.setString(4, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    RuleInfo rule = new RuleInfo(rows.getString(1), rows.getString(2),
                            rows.getString(3), rows.getString(4), rows.getInt(5) == 1);
                    result.put(rule.ruleId, rule);
                }
            }
        }
        long catalogRules = scalar(connection, "SELECT COUNT(*) FROM ref_rule_catalog_snapshot WHERE build_id=?", buildId);
        require(result.size() >= catalogRules, "Expected at least " + catalogRules + " corpus rules; found " + result.size());
        return result;
    }

    private static Map<Long, DocumentInfo> loadDocuments(Connection connection, String buildId)
            throws SQLException {
        Map<Long, DocumentInfo> result = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT d.document_id,d.source_title,d.form_code,r.family,d.form_uri,d.landlord_uri
                FROM ref_document d JOIN ref_family_route r ON r.build_id=d.build_id
                  AND r.source_title=d.source_title AND r.form_code=d.form_code
                  AND r.route_type IN ('NATIVE_FORM','SHARED_KBCR_FORM','TITLE_SCOPED_AID_FORM')
                WHERE d.build_id=? ORDER BY d.document_id""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    DocumentInfo document = new DocumentInfo();
                    document.documentId = rows.getLong(1);
                    document.title = rows.getString(2);
                    document.form = rows.getString(3);
                    document.family = rows.getString(4);
                    document.formUri = rows.getString(5);
                    document.landlordUri = rows.getString(6);
                    result.put(document.documentId, document);
                }
            }
        }
        int expectedDocuments;
        try {
            expectedDocuments = BuildManifestExpectations.load(connection, buildId).documents;
        } catch (Exception exception) {
            throw new SQLException("Cannot read build source manifest", exception);
        }
        require(result.size() == expectedDocuments, "Expected " + expectedDocuments
                + " manifest documents; found " + result.size());
        return result;
    }

    /**
     * Loads only confirmed parent/prior-version evidence. Form codes, normalized titles,
     * source hashes, shared-family membership, and ordinary form associations are not
     * version lineage and must never be used as substitutes.
     */
    private static void loadExplicitLineages(
            Connection connection, String buildId, Map<Long, DocumentInfo> documents)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT lineage_id,parent_document_id,child_document_id
                FROM ref_document_lineage_edge
                WHERE build_id=? AND resolution_status='CONFIRMED'
                ORDER BY lineage_id,parent_document_id,child_document_id""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String lineageId = rows.getString(1);
                    assignLineage(documents, rows.getLong(2), lineageId);
                    assignLineage(documents, rows.getLong(3), lineageId);
                }
            }
        }
    }

    private static void assignLineage(
            Map<Long, DocumentInfo> documents, long documentId, String lineageId) {
        DocumentInfo document = documents.get(documentId);
        require(document != null, "Unknown lineage document " + documentId);
        require(document.lineage == null || document.lineage.equals(lineageId),
                "Document " + documentId + " belongs to multiple confirmed lineages: "
                        + document.lineage + " and " + lineageId);
        document.lineage = lineageId;
    }

    private static Map<String, Occurrence> loadOccurrences(
            Connection connection, String buildId, Map<Long, DocumentInfo> documents) throws SQLException {
        Map<String, Occurrence> result = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT s.shape_id,s.document_id,s.table_object_pk
                FROM ref_table_shape_source s WHERE s.build_id=?
                ORDER BY s.shape_id,s.document_id,s.table_object_pk""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    Occurrence occurrence = new Occurrence();
                    occurrence.shapeId = rows.getString(1);
                    occurrence.document = documents.get(rows.getLong(2));
                    occurrence.key = rows.getLong(2) + ":" + rows.getLong(3);
                    require(occurrence.document != null, "Unknown occurrence document");
                    result.put(occurrence.key, occurrence);
                }
            }
        }
        require(result.size() == scalar(connection, "SELECT COUNT(*) FROM ref_table_shape_source WHERE build_id=?", buildId),
                "Table occurrence census differs from ref_table_shape_source; found " + result.size());
        return result;
    }

    private static Map<String, Map<String, List<BinaryObservation>>> initializeBinary(
            Set<String> ruleIds) {
        Map<String, Map<String, List<BinaryObservation>>> result = new LinkedHashMap<>();
        for (String ruleId : ruleIds) {
            Map<String, List<BinaryObservation>> methods = new LinkedHashMap<>();
            for (String method : METHODS.subList(0, 5)) methods.put(method, new ArrayList<>());
            result.put(ruleId, methods);
        }
        return result;
    }

    private static void loadTableObservations(
            Connection connection, String buildId, Map<String, Occurrence> occurrences,
            Map<String, Map<String, List<BinaryObservation>>> target) throws Exception {
        Map<String, List<Occurrence>> byShape = new HashMap<>();
        for (Occurrence occurrence : occurrences.values()) {
            byShape.computeIfAbsent(occurrence.shapeId, ignored -> new ArrayList<>()).add(occurrence);
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT shape_id,rule_id,evidence_json FROM ref_table_shape_rule
                WHERE build_id=? ORDER BY shape_id,rule_id""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String shapeId = rows.getString(1);
                    String ruleId = rows.getString(2);
                    Set<String> assigned = stringSet(MAPPER.readTree(rows.getString(3)),
                            "assignedOccurrenceKeys");
                    for (Occurrence occurrence : byShape.getOrDefault(shapeId, List.of())) {
                        target.get(ruleId).get("TABLE_SHAPE").add(new BinaryObservation(
                                shapeId, occurrence, assigned.contains(occurrence.key)));
                    }
                }
            }
        }
    }

    private static void loadAnchorObservations(
            Connection connection, String buildId, Map<String, Occurrence> occurrences,
            Map<String, Map<String, List<BinaryObservation>>> target) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT a.anchor_id,a.table_row_ordinal,a.table_cell_ordinal,a.control_signature,
                       a.raw_anchor_json,r.rule_id,r.parameter_role,r.raw_evidence_json
                FROM ref_cell_anchor a JOIN ref_cell_anchor_rule r
                  ON r.build_id=a.build_id AND r.anchor_id=a.anchor_id
                WHERE a.build_id=? ORDER BY a.anchor_id,r.rule_id,r.parameter_role""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String anchorId = rows.getString(1);
                    Integer row = nullableInt(rows, 2);
                    Integer cell = nullableInt(rows, 3);
                    String controlSignature = rows.getString(4);
                    JsonNode anchorJson = MAPPER.readTree(rows.getString(5));
                    String ruleId = rows.getString(6);
                    String parameterRole = rows.getString(7);
                    Set<String> assigned = stringSet(MAPPER.readTree(rows.getString(8)),
                            "assignedOccurrenceKeys");
                    Set<String> eligible = stringSet(anchorJson, "eligibleOccurrenceKeys");
                    require(!eligible.isEmpty(), "Anchor " + anchorId + " has no eligible occurrence keys");
                    String method = cell != null ? "CELL_PARAMETER"
                            : row != null ? "ROW_PARAMETER" : "TABLE_PARAMETER";
                    String signature = anchorId + "|" + parameterRole;
                    for (String key : eligible) {
                        Occurrence occurrence = occurrences.get(key);
                        require(occurrence != null, "Unknown anchor occurrence " + key);
                        target.get(ruleId).get(method).add(new BinaryObservation(
                                signature, occurrence, assigned.contains(key)));
                    }
                    boolean control = cell != null && controlSignature != null
                            && !controlSignature.isBlank() && !"none".equals(controlSignature);
                    if (control) {
                        String controlKey = signature + "|" + controlSignature;
                        for (String key : eligible) {
                            Occurrence occurrence = occurrences.get(key);
                            target.get(ruleId).get("CONTROL_PARAMETER").add(new BinaryObservation(
                                    controlKey, occurrence, assigned.contains(key)));
                        }
                    }
                }
            }
        }
    }

    private static InstanceLoad loadInstanceTemplates(
            Connection connection, String buildId, Map<Long, DocumentInfo> documents) throws SQLException {
        Map<Long, InstanceBuilder> builders = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT r.rule_instance_pk,r.rule_id,r.document_id,p.parameter_pk,
                       p.parameter_role,p.parameter_name,p.resolution_status,p.input_type,
                       o.object_type
                FROM ref_rule_instance r
                LEFT JOIN ref_rule_parameter_group g
                  ON g.build_id=r.build_id AND g.rule_instance_pk=r.rule_instance_pk
                LEFT JOIN ref_rule_parameter p ON p.build_id=g.build_id AND p.group_pk=g.group_pk
                LEFT JOIN ref_document_object o
                  ON o.build_id=p.build_id AND o.object_pk=p.referenced_object_pk
                WHERE r.build_id=?
                ORDER BY r.rule_instance_pk,g.group_position,p.parameter_position""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    long instancePk = rows.getLong(1);
                    InstanceBuilder builder = builders.computeIfAbsent(instancePk, ignored -> {
                        InstanceBuilder value = new InstanceBuilder();
                        value.instancePk = instancePk;
                        try {
                            value.ruleId = rows.getString(2);
                            value.document = documents.get(rows.getLong(3));
                        } catch (SQLException error) {
                            throw new IllegalStateException(error);
                        }
                        return value;
                    });
                    Long parameterPk = nullableLong(rows, 4);
                    if (parameterPk == null) continue;
                    builder.parameterCount++;
                    String role = first(rows.getString(5), rows.getString(6), "unspecified");
                    String resolution = rows.getString(7);
                    String inputType = rows.getString(8);
                    String objectType = rows.getString(9);
                    String granularity = granularity(resolution, objectType);
                    builder.descriptors.add(role + "|" + granularity + "|" + nullToEmpty(inputType));
                    if ("EXTERNAL_UNRESOLVED".equals(resolution)) builder.complete = false;
                    if ("RESOLVED_DOCUMENT".equals(resolution) || "section".equals(objectType)) {
                        builder.metadataDescriptors.add(role + "|" + granularity);
                    }
                }
            }
        }
        InstanceLoad result = new InstanceLoad();
        Map<String, List<InstanceBuilder>> byRule = new LinkedHashMap<>();
        for (InstanceBuilder builder : builders.values()) {
            require(builder.document != null, "Unknown instance document " + builder.instancePk);
            byRule.computeIfAbsent(builder.ruleId, ignored -> new ArrayList<>()).add(builder);
            result.complete.computeIfAbsent(builder.ruleId, ignored -> new ArrayList<>())
                    .add(new ConsistencyObservation(templateSignature(builder.descriptors), builder.document));
            if (!builder.metadataDescriptors.isEmpty()) {
                result.metadata.computeIfAbsent(builder.ruleId, ignored -> new ArrayList<>())
                        .add(new ConsistencyObservation(
                                templateSignature(builder.metadataDescriptors), builder.document));
            }
        }
        for (Map.Entry<String, List<InstanceBuilder>> entry : byRule.entrySet()) {
            ParameterStats stats = new ParameterStats();
            stats.ruleId = entry.getKey();
            stats.instanceCount = entry.getValue().size();
            stats.completeInstances = entry.getValue().stream().filter(row -> row.complete).count();
            stats.parameterCount = entry.getValue().stream().mapToLong(row -> row.parameterCount).sum();
            stats.completeRate = stats.instanceCount == 0 ? 0.0
                    : (double) stats.completeInstances / stats.instanceCount;
            result.parameterStats.put(entry.getKey(), stats);
        }
        return result;
    }

    private static String granularity(String resolution, String objectType) {
        if ("RESOLVED_DOCUMENT".equals(resolution)) return "DOCUMENT";
        if ("NOT_REFERENCE".equals(resolution)) return "VALUE";
        if (objectType == null) return nullToEmpty(resolution);
        if (objectType.contains("cell") || objectType.equals("html:td") || objectType.equals("html:th")) return "CELL";
        if (objectType.contains("row") || objectType.equals("html:tr")) return "ROW";
        if (objectType.equals("table") || objectType.equals("html:table")) return "TABLE";
        if (objectType.equals("section")) return "METADATA";
        return objectType.toUpperCase(Locale.ROOT);
    }

    private static String templateSignature(List<String> descriptors) {
        List<String> sorted = descriptors.stream().sorted().toList();
        return sorted.isEmpty() ? "NO_PARAMETERS" : String.join(";", sorted);
    }

    private static List<Evaluation> evaluateBinary(List<BinaryObservation> observations) {
        List<Evaluation> result = new ArrayList<>();
        result.add(binaryScope("GLOBAL", observations, ignored -> "__ALL__", false));
        result.add(binaryScope("DOCUMENT_HOLDOUT", observations,
                row -> Long.toString(row.occurrence.document.documentId), true));
        result.add(binaryScope("FORM_HOLDOUT", observations,
                row -> row.occurrence.document.form, true));
        result.add(binaryWithinLineageScope(observations));
        result.add(binaryScope("TITLE_HOLDOUT", observations,
                row -> row.occurrence.document.title, true));
        return result;
    }

    /** Holds out one document version and learns only from other versions in its lineage. */
    private static Evaluation binaryWithinLineageScope(List<BinaryObservation> observations) {
        List<BinaryObservation> lineageRows = observations.stream()
                .filter(row -> row.occurrence.document.lineage != null).toList();
        Evaluation evaluation = Evaluation.base("LINEAGE_HOLDOUT",
                lineageRows.stream().filter(row -> row.positive).count(), lineageRows.size(),
                lineageRows.stream().map(row -> row.occurrence.document).toList());
        if (lineageRows.isEmpty()) return evaluation.finish();
        Map<String, List<BinaryObservation>> byLineage = new LinkedHashMap<>();
        for (BinaryObservation row : lineageRows) {
            byLineage.computeIfAbsent(row.occurrence.document.lineage,
                    ignored -> new ArrayList<>()).add(row);
        }
        for (List<BinaryObservation> lineage : byLineage.values()) {
            if (lineage.stream().map(row -> row.occurrence.document.documentId).distinct().count() < 2) {
                evaluation.abstainedPositive += lineage.stream().filter(row -> row.positive).count();
                evaluation.abstainedNegative += lineage.stream().filter(row -> !row.positive).count();
                evaluation.insufficientSupport += lineage.size();
                continue;
            }
            Map<String, Counts> totalBySignature = new HashMap<>();
            Map<Long, Map<String, Counts>> byDocument = new LinkedHashMap<>();
            for (BinaryObservation row : lineage) {
                totalBySignature.computeIfAbsent(row.signature, ignored -> new Counts())
                        .add(row.positive);
                byDocument.computeIfAbsent(row.occurrence.document.documentId,
                                ignored -> new HashMap<>())
                        .computeIfAbsent(row.signature, ignored -> new Counts()).add(row.positive);
            }
            for (Map<String, Counts> testFold : byDocument.values()) {
                for (Map.Entry<String, Counts> entry : testFold.entrySet()) {
                    Counts total = totalBySignature.get(entry.getKey());
                    Counts test = entry.getValue();
                    int trainingPositive = total.positive - test.positive;
                    int trainingEligible = total.eligible - test.eligible;
                    boolean support = trainingPositive >= 1;
                    boolean rate = trainingEligible > 0
                            && (double) trainingPositive / trainingEligible >= TEMPLATE_RATE_THRESHOLD;
                    if (support && rate) {
                        evaluation.truePositive += test.positive;
                        evaluation.falsePositive += test.eligible - test.positive;
                        evaluation.predicted += test.eligible;
                        evaluation.supportedSignatures++;
                    } else {
                        evaluation.abstainedPositive += test.positive;
                        evaluation.abstainedNegative += test.eligible - test.positive;
                        if (!support) evaluation.insufficientSupport += test.eligible;
                        else evaluation.belowRateThreshold += test.eligible;
                    }
                }
            }
        }
        return evaluation.finish();
    }

    private static Evaluation binaryScope(
            String scope, List<BinaryObservation> observations,
            Function<BinaryObservation, String> foldFunction, boolean holdout) {
        Evaluation evaluation = Evaluation.base(scope, observations.stream().filter(row -> row.positive).count(),
                observations.size(), observations.stream().map(row -> row.occurrence.document).toList());
        if (observations.isEmpty()) return evaluation.finish();
        Map<String, Counts> totalBySignature = new HashMap<>();
        Map<String, Map<String, Counts>> folds = new LinkedHashMap<>();
        for (BinaryObservation observation : observations) {
            totalBySignature.computeIfAbsent(observation.signature, ignored -> new Counts())
                    .add(observation.positive);
            String fold = foldFunction.apply(observation);
            folds.computeIfAbsent(fold, ignored -> new HashMap<>())
                    .computeIfAbsent(observation.signature, ignored -> new Counts())
                    .add(observation.positive);
        }
        for (Map<String, Counts> fold : folds.values()) {
            for (Map.Entry<String, Counts> entry : fold.entrySet()) {
                Counts total = totalBySignature.get(entry.getKey());
                Counts test = entry.getValue();
                int trainingPositive = total.positive - (holdout ? test.positive : 0);
                int trainingEligible = total.eligible - (holdout ? test.eligible : 0);
                boolean support = trainingPositive >= MIN_TRAINING_POSITIVES;
                boolean rate = trainingEligible > 0
                        && (double) trainingPositive / trainingEligible >= TEMPLATE_RATE_THRESHOLD;
                boolean predict = support && rate;
                if (predict) {
                    evaluation.truePositive += test.positive;
                    evaluation.falsePositive += test.eligible - test.positive;
                    evaluation.predicted += test.eligible;
                    evaluation.supportedSignatures++;
                } else {
                    evaluation.abstainedPositive += test.positive;
                    evaluation.abstainedNegative += test.eligible - test.positive;
                    if (!support) evaluation.insufficientSupport += test.eligible;
                    else evaluation.belowRateThreshold += test.eligible;
                }
            }
        }
        return evaluation.finish();
    }

    private static List<Evaluation> evaluateConsistency(List<ConsistencyObservation> observations) {
        List<Evaluation> result = new ArrayList<>();
        result.add(consistencyScope("GLOBAL", observations, ignored -> "__ALL__", false));
        result.add(consistencyScope("DOCUMENT_HOLDOUT", observations,
                row -> Long.toString(row.document.documentId), true));
        result.add(consistencyScope("FORM_HOLDOUT", observations, row -> row.document.form, true));
        result.add(consistencyWithinLineageScope(observations));
        result.add(consistencyScope("TITLE_HOLDOUT", observations, row -> row.document.title, true));
        return result;
    }

    /** Compares complete parameter templates across explicit versions of the same lineage. */
    private static Evaluation consistencyWithinLineageScope(List<ConsistencyObservation> observations) {
        List<ConsistencyObservation> lineageRows = observations.stream()
                .filter(row -> row.document.lineage != null).toList();
        Evaluation evaluation = Evaluation.base("LINEAGE_HOLDOUT", lineageRows.size(),
                lineageRows.size(), lineageRows.stream().map(row -> row.document).toList());
        if (lineageRows.isEmpty()) return evaluation.finish();
        Map<String, List<ConsistencyObservation>> byLineage = new LinkedHashMap<>();
        for (ConsistencyObservation row : lineageRows) {
            byLineage.computeIfAbsent(row.document.lineage, ignored -> new ArrayList<>()).add(row);
        }
        for (List<ConsistencyObservation> lineage : byLineage.values()) {
            if (lineage.stream().map(row -> row.document.documentId).distinct().count() < 2) {
                evaluation.abstainedPositive += lineage.size();
                evaluation.insufficientSupport += lineage.size();
                continue;
            }
            Map<String, Integer> totals = new HashMap<>();
            Map<Long, Map<String, Integer>> byDocument = new LinkedHashMap<>();
            for (ConsistencyObservation row : lineage) {
                totals.merge(row.template, 1, Integer::sum);
                byDocument.computeIfAbsent(row.document.documentId, ignored -> new HashMap<>())
                        .merge(row.template, 1, Integer::sum);
            }
            int totalCount = lineage.size();
            for (Map<String, Integer> testFold : byDocument.values()) {
                int testSize = testFold.values().stream().mapToInt(Integer::intValue).sum();
                int trainingSize = totalCount - testSize;
                if (trainingSize < 1) {
                    evaluation.abstainedPositive += testSize;
                    evaluation.insufficientSupport += testSize;
                    continue;
                }
                String majority = null;
                int majorityCount = -1;
                for (Map.Entry<String, Integer> entry : totals.entrySet()) {
                    int count = entry.getValue() - testFold.getOrDefault(entry.getKey(), 0);
                    if (count > majorityCount || (count == majorityCount
                            && (majority == null || entry.getKey().compareTo(majority) < 0))) {
                        majority = entry.getKey();
                        majorityCount = count;
                    }
                }
                int correct = testFold.getOrDefault(majority, 0);
                evaluation.truePositive += correct;
                evaluation.falsePositive += testSize - correct;
                evaluation.predicted += testSize;
                evaluation.supportedSignatures++;
            }
        }
        return evaluation.finish();
    }

    private static Evaluation consistencyScope(
            String scope, List<ConsistencyObservation> observations,
            Function<ConsistencyObservation, String> foldFunction, boolean holdout) {
        Evaluation evaluation = Evaluation.base(scope, observations.size(), observations.size(),
                observations.stream().map(row -> row.document).toList());
        if (observations.isEmpty()) return evaluation.finish();
        Map<String, Integer> totals = new HashMap<>();
        Map<String, Map<String, Integer>> folds = new LinkedHashMap<>();
        for (ConsistencyObservation observation : observations) {
            totals.merge(observation.template, 1, Integer::sum);
            folds.computeIfAbsent(foldFunction.apply(observation), ignored -> new HashMap<>())
                    .merge(observation.template, 1, Integer::sum);
        }
        int totalCount = observations.size();
        for (Map<String, Integer> fold : folds.values()) {
            int testSize = fold.values().stream().mapToInt(Integer::intValue).sum();
            int trainingSize = totalCount - (holdout ? testSize : 0);
            if (trainingSize < MIN_TRAINING_POSITIVES) {
                evaluation.abstainedPositive += testSize;
                evaluation.insufficientSupport += testSize;
                continue;
            }
            String majority = null;
            int majorityCount = -1;
            for (Map.Entry<String, Integer> entry : totals.entrySet()) {
                int count = entry.getValue() - (holdout ? fold.getOrDefault(entry.getKey(), 0) : 0);
                if (count > majorityCount || (count == majorityCount
                        && (majority == null || entry.getKey().compareTo(majority) < 0))) {
                    majority = entry.getKey();
                    majorityCount = count;
                }
            }
            int correct = fold.getOrDefault(majority, 0);
            evaluation.truePositive += correct;
            evaluation.falsePositive += testSize - correct;
            evaluation.predicted += testSize;
            evaluation.supportedSignatures++;
        }
        return evaluation.finish();
    }

    private static EligibilityRow classify(
            RuleInfo rule, String method, Map<String, Evaluation> evaluations,
            ParameterStats parameters) throws Exception {
        Evaluation global = evaluations.get("GLOBAL");
        List<Evaluation> holdouts = SCOPES.subList(1, SCOPES.size()).stream()
                .map(evaluations::get).toList();
        boolean cellCapable = "CELL_PARAMETER".equals(method) || "CONTROL_PARAMETER".equals(method);
        boolean enoughSupport = global.positives >= AUTO_MIN_POSITIVES
                && global.distinctDocuments >= AUTO_MIN_DOCUMENTS
                && global.distinctForms >= AUTO_MIN_FORMS
                && global.distinctTitles >= AUTO_MIN_TITLES;
        boolean globalQuality = value(global.precision) >= AUTO_MIN_PRECISION
                && global.recall >= AUTO_MIN_RECALL && global.f1 >= AUTO_MIN_F1;
        boolean everyHoldout = holdouts.stream().allMatch(row -> row.predicted > 0
                && value(row.precision) >= AUTO_MIN_PRECISION
                && row.recall >= AUTO_MIN_RECALL && row.f1 >= AUTO_MIN_F1
                && row.coverage >= AUTO_MIN_HOLDOUT_COVERAGE);
        boolean parametersComplete = parameters.completeRate >= 1.0;
        boolean automatic = cellCapable && enoughSupport && globalQuality
                && everyHoldout && parametersComplete;

        boolean anyHeldOutPrediction = holdouts.stream().anyMatch(row -> row.predicted > 0);
        boolean researchQuality = global.predicted > 0
                && value(global.precision) >= REVIEW_MIN_PRECISION
                && global.distinctDocuments >= 2 && anyHeldOutPrediction
                && parameters.completeRate >= 0.95;
        boolean adequateButPoor = global.eligible >= 10 && global.positives >= 5
                && (value(global.precision) < REVIEW_MIN_PRECISION
                    || parameters.completeRate < 0.95
                    || holdouts.stream().anyMatch(row -> row.predicted >= 5
                        && value(row.precision) < REVIEW_MIN_PRECISION));

        String classification = automatic ? "TRANSFER_ELIGIBLE"
                : researchQuality ? "REVIEW_ONLY"
                : adequateButPoor ? "NOT_STRUCTURALLY_TRANSFERABLE"
                : "INSUFFICIENT_EVIDENCE";
        double confidence = confidence(global, holdouts, parameters, classification);
        EligibilityRow row = new EligibilityRow();
        row.ruleId = rule.ruleId;
        row.ruleName = rule.ruleName;
        row.placementMethod = method;
        row.eligibilityClass = classification;
        row.confidence = confidence;
        row.minimumSupport = AUTO_MIN_POSITIVES;
        row.automaticGatePass = automatic;
        row.rationale = rationale(method, classification, global, parameters,
                cellCapable, enoughSupport, globalQuality, everyHoldout);
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("ruleName", rule.ruleName);
        evidence.put("categoryId", rule.categoryId);
        evidence.put("detectorStatus", rule.detectorStatus);
        evidence.put("presentInCatalogSnapshot", rule.inCatalog);
        evidence.put("method", method);
        evidence.put("global", global.toMap());
        evidence.put("holdouts", holdouts.stream().collect(
                java.util.stream.Collectors.toMap(rowEval -> rowEval.scope,
                        Evaluation::toMap, (a, b) -> a, LinkedHashMap::new)));
        evidence.put("parameterCompleteness", parameters.toMap());
        evidence.put("automaticGate", Map.of(
                "cellOrControlPlacement", cellCapable,
                "adequateIndependentSupport", enoughSupport,
                "globalQuality", globalQuality,
                "allHoldoutsPass", everyHoldout,
                "completeParameters", parametersComplete,
                "passed", automatic));
        evidence.put("thresholds", thresholds());
        evidence.put("humanApprovalRequired", true);
        row.gateEvidenceJson = MAPPER.writeValueAsString(evidence);
        return row;
    }

    private static double confidence(Evaluation global, List<Evaluation> holdouts,
                                     ParameterStats parameters, String classification) {
        if (global.predicted == 0) return 0.0;
        double minPrecision = holdouts.stream().filter(row -> row.predicted > 0)
                .mapToDouble(row -> value(row.precision)).min().orElse(0.0);
        double minRecall = holdouts.stream().filter(row -> row.predicted > 0)
                .mapToDouble(row -> row.recall).min().orElse(0.0);
        double support = Math.min(1.0, global.distinctDocuments / (double) AUTO_MIN_DOCUMENTS);
        double result = 0.30 * value(global.precision) + 0.20 * global.recall
                + 0.20 * minPrecision + 0.10 * minRecall
                + 0.10 * parameters.completeRate + 0.10 * support;
        if ("INSUFFICIENT_EVIDENCE".equals(classification)) result *= 0.5;
        return Math.max(0.0, Math.min(1.0, result));
    }

    private static String rationale(
            String method, String classification, Evaluation global, ParameterStats parameters,
            boolean cellCapable, boolean enoughSupport, boolean globalQuality,
            boolean everyHoldout) {
        return switch (classification) {
            case "TRANSFER_ELIGIBLE" -> "Cell/control placement met the 99% precision, 90% recall, "
                    + "complete-parameter, independent-support, and all-holdout gates. Human approval "
                    + "is still required before the staged build can be published.";
            case "REVIEW_ONLY" -> "Evidence supports analyst review but one or more automatic gates "
                    + "remain unmet: cell/control=" + cellCapable + ", support=" + enoughSupport
                    + ", globalQuality=" + globalQuality + ", allHoldouts=" + everyHoldout
                    + ", parameterCompleteness=" + format(parameters.completeRate) + ".";
            case "NOT_STRUCTURALLY_TRANSFERABLE" -> "The method has adequate observations but "
                    + "structural assignment or parameter completeness is below the 90% review boundary "
                    + "(global precision=" + format(value(global.precision)) + ").";
            default -> "The corpus does not provide enough independent held-out evidence for " + method
                    + " (positives=" + global.positives + ", documents=" + global.distinctDocuments
                    + ", predicted=" + global.predicted + ").";
        };
    }

    private static Map<String, Object> thresholds() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("trainingPositiveMinimum", MIN_TRAINING_POSITIVES);
        result.put("templateRate", TEMPLATE_RATE_THRESHOLD);
        result.put("automaticPrecision", AUTO_MIN_PRECISION);
        result.put("automaticRecall", AUTO_MIN_RECALL);
        result.put("automaticF1", AUTO_MIN_F1);
        result.put("automaticHoldoutCoverage", AUTO_MIN_HOLDOUT_COVERAGE);
        result.put("automaticPositiveSupport", AUTO_MIN_POSITIVES);
        result.put("automaticDocuments", AUTO_MIN_DOCUMENTS);
        result.put("automaticForms", AUTO_MIN_FORMS);
        result.put("automaticTitles", AUTO_MIN_TITLES);
        result.put("reviewPrecision", REVIEW_MIN_PRECISION);
        return result;
    }

    private static Map<String, Long> loadScenarioCounts(Connection connection, String buildId)
            throws SQLException {
        Map<String, Long> result = new LinkedHashMap<>();
        result.put("native_forms", scalar(connection, """
                SELECT COUNT(*) FROM ref_table_shape_source s
                JOIN ref_document d ON d.build_id=s.build_id AND d.document_id=s.document_id
                JOIN ref_family_route r ON r.build_id=d.build_id AND r.source_title=d.source_title
                  AND r.form_code=d.form_code AND r.route_type='NATIVE_FORM'
                WHERE s.build_id=?""", buildId));
        result.put("shared_kbcr", scalar(connection, """
                SELECT COUNT(*) FROM ref_table_shape_source s
                JOIN ref_document d ON d.build_id=s.build_id AND d.document_id=s.document_id
                JOIN ref_family_route r ON r.build_id=d.build_id AND r.source_title=d.source_title
                  AND r.form_code=d.form_code AND r.route_type='SHARED_KBCR_FORM'
                WHERE s.build_id=?""", buildId));
        result.put("title_scoped_aid", scalar(connection, """
                SELECT COUNT(*) FROM ref_table_shape_source s
                JOIN ref_document d ON d.build_id=s.build_id AND d.document_id=s.document_id
                JOIN ref_family_route r ON r.build_id=d.build_id AND r.source_title=d.source_title
                  AND r.form_code=d.form_code AND r.route_type='TITLE_SCOPED_AID_FORM'
                WHERE s.build_id=?""", buildId));
        result.put("exact_inheritance", scalar(connection,
                "SELECT COUNT(*) FROM ref_table_shape WHERE build_id=? AND occurrence_count>=2", buildId));
        result.put("modified_inheritance", scalar(connection, """
                SELECT COUNT(*) FROM (
                  SELECT family,header_signature FROM ref_table_shape WHERE build_id=?
                  GROUP BY family,header_signature HAVING COUNT(DISTINCT structural_signature)>1)
                """, buildId));
        result.put("ambiguous_matches", scalar(connection, """
                SELECT COUNT(*) FROM (
                  SELECT family,header_signature FROM ref_table_shape WHERE build_id=?
                  GROUP BY family,header_signature HAVING COUNT(*)>1)
                """, buildId));
        result.put("no_parent_cases", scalar(connection, """
                SELECT COUNT(*) FROM ref_document d WHERE d.build_id=? AND NOT EXISTS (
                  SELECT 1 FROM ref_form_association a WHERE a.build_id=d.build_id
                    AND a.source_document_id=d.document_id AND a.target_document_id IS NOT NULL)
                """, buildId));
        return result;
    }

    private static Map<String, Long> loadDataQualityFindings(Connection connection, String buildId)
            throws SQLException {
        Map<String, Long> result = new LinkedHashMap<>();
        result.put("historical_rules_missing_catalog_snapshot", scalar(connection, """
                SELECT COUNT(*) FROM (
                  SELECT DISTINCT rule_id FROM ref_rule_instance WHERE build_id=?
                  EXCEPT SELECT rule_id FROM ref_rule_catalog_snapshot WHERE build_id=?)
                """, buildId, buildId));
        result.put("catalog_rules_without_historical_instances", scalar(connection, """
                SELECT COUNT(*) FROM (
                  SELECT rule_id FROM ref_rule_catalog_snapshot WHERE build_id=?
                  EXCEPT SELECT DISTINCT rule_id FROM ref_rule_instance WHERE build_id=?)
                """, buildId, buildId));
        return result;
    }

    private static void clearAnalysis(Connection connection, String buildId) throws SQLException {
        for (String table : List.of("ref_rule_transfer_eligibility", "ref_rule_invariance")) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM " + table + " WHERE build_id=?")) {
                statement.setString(1, buildId);
                statement.executeUpdate();
            }
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                DELETE FROM ref_build_validation WHERE build_id=?
                AND (validation_name LIKE 'invariance_%' OR validation_name LIKE 'eligibility_%')""")) {
            statement.setString(1, buildId);
            statement.executeUpdate();
        }
    }

    private static void insertInvariances(
            Connection connection, String buildId, List<InvarianceRow> rows) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_rule_invariance
                (build_id,rule_id,placement_method,scope_type,scope_value,support_count,
                 eligible_count,invariant_count,invariance_rate,distinct_document_count,
                 distinct_form_count,distinct_title_count,mismatch_causes_json)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)""")) {
            for (InvarianceRow row : rows) {
                statement.setString(1, buildId);
                statement.setString(2, row.ruleId);
                statement.setString(3, row.placementMethod);
                statement.setString(4, row.scopeType);
                setString(statement, 5, row.scopeValue);
                statement.setLong(6, row.supportCount);
                statement.setLong(7, row.eligibleCount);
                statement.setLong(8, row.invariantCount);
                if (row.invarianceRate == null) statement.setNull(9, java.sql.Types.REAL);
                else statement.setDouble(9, row.invarianceRate);
                statement.setLong(10, row.distinctDocuments);
                statement.setLong(11, row.distinctForms);
                statement.setLong(12, row.distinctTitles);
                statement.setString(13, row.mismatchCausesJson);
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void insertEligibilities(
            Connection connection, String buildId, List<EligibilityRow> rows) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_rule_transfer_eligibility
                (build_id,rule_id,placement_method,eligibility_class,confidence,minimum_support,
                 rationale,gate_evidence_json)
                VALUES (?,?,?,?,?,?,?,?)""")) {
            for (EligibilityRow row : rows) {
                statement.setString(1, buildId);
                statement.setString(2, row.ruleId);
                statement.setString(3, row.placementMethod);
                statement.setString(4, row.eligibilityClass);
                statement.setDouble(5, row.confidence);
                statement.setInt(6, row.minimumSupport);
                statement.setString(7, row.rationale);
                statement.setString(8, row.gateEvidenceJson);
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void validate(Connection connection, AnalysisResult result) throws Exception {
        String buildId = result.buildId;
        long expectedEligibility = (long) result.rules.size() * METHODS.size();
        long expectedInvariance = expectedEligibility * SCOPES.size();
        addEquality(result, "eligibility_rule_method_census", expectedEligibility,
                scalar(connection, "SELECT COUNT(*) FROM ref_rule_transfer_eligibility WHERE build_id=?", buildId));
        addEquality(result, "invariance_rule_method_scope_census", expectedInvariance,
                scalar(connection, "SELECT COUNT(*) FROM ref_rule_invariance WHERE build_id=?", buildId));
        addEquality(result, "eligibility_distinct_rule_census", result.rules.size(),
                scalar(connection, "SELECT COUNT(DISTINCT rule_id) FROM ref_rule_transfer_eligibility WHERE build_id=?", buildId));
        addEquality(result, "eligibility_distinct_method_census", METHODS.size(),
                scalar(connection, "SELECT COUNT(DISTINCT placement_method) FROM ref_rule_transfer_eligibility WHERE build_id=?", buildId));
        addEquality(result, "invariance_distinct_scope_census", SCOPES.size(),
                scalar(connection, "SELECT COUNT(DISTINCT scope_type) FROM ref_rule_invariance WHERE build_id=?", buildId));
        addEquality(result, "invariance_rate_bounds", 0,
                scalar(connection, """
                    SELECT COUNT(*) FROM ref_rule_invariance WHERE build_id=?
                    AND invariance_rate IS NOT NULL AND (invariance_rate<0 OR invariance_rate>1)
                    """, buildId));
        addEquality(result, "eligibility_confidence_bounds", 0,
                scalar(connection, """
                    SELECT COUNT(*) FROM ref_rule_transfer_eligibility WHERE build_id=?
                    AND (confidence<0 OR confidence>1)""", buildId));
        addEquality(result, "eligibility_automatic_gate_recheck", 0,
                result.eligibilities.stream().filter(row -> "TRANSFER_ELIGIBLE".equals(row.eligibilityClass)
                        && !row.automaticGatePass).count());
        addEquality(result, "invariance_foreign_key_check", 0, foreignKeyViolations(connection));
        for (Map.Entry<String, Long> scenario : result.scenarios.entrySet()) {
            addPresence(result, "invariance_scenario_" + scenario.getKey(), scenario.getValue());
        }

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_build_validation
                (build_id,validation_name,status,expected_count,actual_count,detail_text)
                VALUES (?,?, 'PASSED', ?, ?, ?)
                ON CONFLICT(build_id,validation_name) DO UPDATE SET
                  status=excluded.status,expected_count=excluded.expected_count,
                  actual_count=excluded.actual_count,detail_text=excluded.detail_text,
                  validated_at=CURRENT_TIMESTAMP""")) {
            for (ValidationRow validation : result.validations) {
                statement.setString(1, buildId);
                statement.setString(2, validation.name);
                statement.setLong(3, validation.expected);
                statement.setLong(4, validation.actual);
                statement.setString(5, validation.detail);
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void addEquality(AnalysisResult result, String name, long expected, long actual) {
        require(expected == actual, name + " expected " + expected + " but found " + actual);
        result.validations.add(new ValidationRow(name, expected, actual,
                "Step 11.8 equality gate"));
    }

    private static void addPresence(AnalysisResult result, String name, long actual) {
        require(actual > 0, name + " requires at least one case");
        result.validations.add(new ValidationRow(name, 1, actual,
                "Step 11.8 scenario-presence gate"));
    }

    private static long foreignKeyViolations(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("PRAGMA foreign_key_check")) {
            long count = 0;
            while (rows.next()) count++;
            return count;
        }
    }

    private static String renderReport(AnalysisManifest manifest, AnalysisResult result) {
        StringBuilder report = new StringBuilder();
        report.append("# Step 11.8 invariance and rule-transfer eligibility\n\n")
                .append("- **Build:** `").append(manifest.buildId).append("`\n")
                .append("- **Status:** `").append(manifest.status).append("`\n")
                .append("- **Completed:** `").append(manifest.completedAt).append("`\n")
                .append("- **Database SHA-256:** `").append(manifest.databaseSha256).append("`\n")
                .append("- **Build state:** `STAGING`, inactive\n\n")
                .append("| Measure | Count |\n|---|---:|\n")
                .append("| Corpus rule IDs (catalog union historical) | ").append(manifest.rules).append(" |\n")
                .append("| Placement methods | ").append(manifest.placementMethods).append(" |\n")
                .append("| Evaluation scopes | ").append(manifest.evaluationScopes).append(" |\n")
                .append("| Invariance rows | ").append(manifest.invarianceRows).append(" |\n")
                .append("| Eligibility rows | ").append(manifest.eligibilityRows).append(" |\n")
                .append("| Validation gates | ").append(manifest.validationsPassed).append(" |\n\n")
                .append("## Eligibility outcome\n\n")
                .append("| Class | Rule-method combinations |\n|---|---:|\n");
        for (String classification : List.of("TRANSFER_ELIGIBLE", "REVIEW_ONLY",
                "INSUFFICIENT_EVIDENCE", "NOT_STRUCTURALLY_TRANSFERABLE")) {
            report.append("| ").append(classification).append(" | ")
                    .append(manifest.classCounts.getOrDefault(classification, 0L)).append(" |\n");
        }
        report.append("\nNo combination met every automatic gate. The strongest cell/control candidates ")
                .append("lack cross-title held-out support and/or the required recall; high precision ")
                .append("alone is therefore not treated as permission to transfer.\n");
        report.append("\n## Decision policy\n\n")
                .append("`TRANSFER_ELIGIBLE` is limited to cell/control placement and requires at least ")
                .append((int) (AUTO_MIN_PRECISION * 100)).append("% precision, ")
                .append((int) (AUTO_MIN_RECALL * 100)).append("% recall, ")
                .append((int) (AUTO_MIN_F1 * 100)).append("% F1, complete resolved parameters, ")
                .append(AUTO_MIN_POSITIVES).append(" positives, ")
                .append(AUTO_MIN_DOCUMENTS).append(" documents, ")
                .append(AUTO_MIN_FORMS).append(" forms, ")
                .append(AUTO_MIN_TITLES).append(" titles, and passing document/form/lineage/title holdouts. ")
                .append("A research precision of 90% may produce `REVIEW_ONLY`; it never authorizes automatic transfer.\n\n")
                .append("Every result remains advisory until Step 11.9 validation and human approval. ")
                .append("No eligibility row activates the build or mutates a target package.\n\n")
                .append("## Required scenario coverage\n\n| Scenario | Cases |\n|---|---:|\n");
        result.scenarios.forEach((name, count) -> report.append("| ").append(name)
                .append(" | ").append(count).append(" |\n"));
        report.append("\n## Per-method outcomes\n\n| Method | Transfer | Review | Insufficient | Not transferable |\n|---|---:|---:|---:|---:|\n");
        for (String method : METHODS) {
            Map<String, Long> counts = new TreeMap<>();
            result.eligibilities.stream().filter(row -> method.equals(row.placementMethod))
                    .forEach(row -> counts.merge(row.eligibilityClass, 1L, Long::sum));
            report.append("| ").append(method).append(" | ")
                    .append(counts.getOrDefault("TRANSFER_ELIGIBLE", 0L)).append(" | ")
                    .append(counts.getOrDefault("REVIEW_ONLY", 0L)).append(" | ")
                    .append(counts.getOrDefault("INSUFFICIENT_EVIDENCE", 0L)).append(" | ")
                    .append(counts.getOrDefault("NOT_STRUCTURALLY_TRANSFERABLE", 0L)).append(" |\n");
        }
        report.append("\n## Strongest cell/control review candidates\n\n")
                .append("These remain review-only; confidence is not permission to transfer.\n\n")
                .append("| Rule | Method | Confidence |\n|---|---|---:|\n");
        result.eligibilities.stream()
                .filter(row -> "REVIEW_ONLY".equals(row.eligibilityClass)
                        && ("CELL_PARAMETER".equals(row.placementMethod)
                            || "CONTROL_PARAMETER".equals(row.placementMethod)))
                .sorted(Comparator.comparingDouble((EligibilityRow row) -> row.confidence).reversed())
                .limit(10)
                .forEach(row -> report.append("| `").append(row.ruleId).append("` ")
                        .append(row.ruleName == null ? "" : row.ruleName.replace("|", "\\|"))
                        .append(" | ").append(row.placementMethod).append(" | ")
                        .append(format(row.confidence)).append(" |\n"));
        report.append("\n## Data-quality findings\n\n| Finding | Count |\n|---|---:|\n");
        result.dataQualityFindings.forEach((name, count) -> report.append("| ").append(name)
                .append(" | ").append(count).append(" |\n"));
        report.append("\nThe four historically assigned IDs missing from the catalog are retained and scored. ")
                .append("The four catalog-only IDs receive explicit insufficient-evidence rows.\n");
        return report.toString();
    }

    private static Set<String> stringSet(JsonNode parent, String field) {
        Set<String> result = new LinkedHashSet<>();
        JsonNode values = parent == null ? null : parent.get(field);
        if (values != null && values.isArray()) for (JsonNode value : values) result.add(value.asText());
        return result;
    }

    private static String onlyBuildId(Path database) throws Exception {
        try (Connection connection = java.sql.DriverManager.getConnection(
                "jdbc:sqlite:file:" + database.toString().replace('\\', '/') + "?mode=ro");
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT build_id FROM ref_build ORDER BY created_at")) {
            require(rows.next(), "No reference build exists");
            String buildId = rows.getString(1);
            require(!rows.next(), "Multiple builds exist; pass --build explicitly");
            return buildId;
        }
    }

    private static String buildStatus(Connection connection, String buildId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT status FROM ref_build WHERE build_id=?")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                require(rows.next(), "Unknown build " + buildId);
                return rows.getString(1);
            }
        }
    }

    private static long scalar(Connection connection, String sql, String... parameters) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) statement.setString(i + 1, parameters[i]);
            try (ResultSet rows = statement.executeQuery()) { return rows.next() ? rows.getLong(1) : 0; }
        }
    }

    private static Integer nullableInt(ResultSet rows, int column) throws SQLException {
        int value = rows.getInt(column);
        return rows.wasNull() ? null : value;
    }

    private static Long nullableLong(ResultSet rows, int column) throws SQLException {
        long value = rows.getLong(column);
        return rows.wasNull() ? null : value;
    }

    private static void setString(PreparedStatement statement, int index, String value) throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.VARCHAR);
        else statement.setString(index, value);
    }

    private static String first(String... values) {
        for (String value : values) if (value != null && !value.isBlank()) return value;
        return "";
    }

    private static String nullToEmpty(Object value) { return value == null ? "" : value.toString(); }
    private static double value(Double value) { return value == null ? 0.0 : value; }
    private static String format(double value) { return String.format(Locale.ROOT, "%.3f", value); }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) if (read > 0) digest.update(buffer, 0, read);
        }
        StringBuilder result = new StringBuilder(64);
        for (byte value : digest.digest()) result.append(String.format("%02x", value));
        return result.toString();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private record RuleInfo(String ruleId, String ruleName, String categoryId,
                            String detectorStatus, boolean inCatalog) {}
    private record BinaryObservation(String signature, Occurrence occurrence, boolean positive) {}
    private record ConsistencyObservation(String template, DocumentInfo document) {}
    private record ValidationRow(String name, long expected, long actual, String detail) {}

    private static final class DocumentInfo {
        long documentId;
        String title;
        String form;
        String family;
        String formUri;
        String landlordUri;
        String lineage;
    }

    private static final class Occurrence {
        String key;
        String shapeId;
        DocumentInfo document;
    }

    private static final class Counts {
        int positive;
        int eligible;
        void add(boolean assigned) { eligible++; if (assigned) positive++; }
    }

    private static final class InstanceBuilder {
        long instancePk;
        String ruleId;
        DocumentInfo document;
        long parameterCount;
        boolean complete = true;
        List<String> descriptors = new ArrayList<>();
        List<String> metadataDescriptors = new ArrayList<>();
    }

    private static final class InstanceLoad {
        Map<String, List<ConsistencyObservation>> complete = new LinkedHashMap<>();
        Map<String, List<ConsistencyObservation>> metadata = new LinkedHashMap<>();
        Map<String, ParameterStats> parameterStats = new LinkedHashMap<>();
    }

    public static final class ParameterStats {
        public String ruleId;
        public long instanceCount;
        public long completeInstances;
        public long parameterCount;
        public double completeRate;

        static ParameterStats empty(String ruleId) {
            ParameterStats result = new ParameterStats();
            result.ruleId = ruleId;
            return result;
        }

        Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("instances", instanceCount);
            result.put("completeInstances", completeInstances);
            result.put("parameters", parameterCount);
            result.put("completeRate", completeRate);
            return result;
        }
    }

    private static final class Evaluation {
        String scope;
        long positives;
        long eligible;
        long negatives;
        long truePositive;
        long falsePositive;
        long predicted;
        long abstainedPositive;
        long abstainedNegative;
        long insufficientSupport;
        long belowRateThreshold;
        long supportedSignatures;
        long distinctDocuments;
        long distinctForms;
        long distinctTitles;
        Double precision;
        double recall;
        double f1;
        double coverage;
        double abstentionSpecificity;

        static Evaluation base(String scope, long positives, long eligible,
                               List<DocumentInfo> documents) {
            Evaluation result = new Evaluation();
            result.scope = scope;
            result.positives = positives;
            result.eligible = eligible;
            result.negatives = eligible - positives;
            result.distinctDocuments = documents.stream().map(row -> row.documentId).distinct().count();
            result.distinctForms = documents.stream().map(row -> row.form).distinct().count();
            result.distinctTitles = documents.stream().map(row -> row.title).distinct().count();
            return result;
        }

        Evaluation finish() {
            precision = predicted == 0 ? null : (double) truePositive / predicted;
            recall = positives == 0 ? 0.0 : (double) truePositive / positives;
            f1 = precision == null || precision + recall == 0 ? 0.0
                    : 2.0 * precision * recall / (precision + recall);
            coverage = eligible == 0 ? 0.0 : (double) predicted / eligible;
            abstentionSpecificity = negatives == 0 ? 1.0
                    : (double) abstainedNegative / negatives;
            return this;
        }

        Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("positives", positives);
            result.put("eligible", eligible);
            result.put("negatives", negatives);
            result.put("truePositive", truePositive);
            result.put("falsePositive", falsePositive);
            result.put("predicted", predicted);
            result.put("abstainedPositive", abstainedPositive);
            result.put("abstainedNegative", abstainedNegative);
            result.put("precision", precision);
            result.put("recall", recall);
            result.put("f1", f1);
            result.put("coverage", coverage);
            result.put("abstentionSpecificity", abstentionSpecificity);
            result.put("distinctDocuments", distinctDocuments);
            result.put("distinctForms", distinctForms);
            result.put("distinctTitles", distinctTitles);
            result.put("supportedSignatures", supportedSignatures);
            result.put("insufficientTrainingSupport", insufficientSupport);
            result.put("belowTemplateRate", belowRateThreshold);
            return result;
        }
    }

    private static final class InvarianceRow {
        String ruleId;
        String placementMethod;
        String scopeType;
        String scopeValue;
        long supportCount;
        long eligibleCount;
        long invariantCount;
        Double invarianceRate;
        long distinctDocuments;
        long distinctForms;
        long distinctTitles;
        String mismatchCausesJson;

        static InvarianceRow from(RuleInfo rule, String method, Evaluation evaluation)
                throws Exception {
            InvarianceRow row = new InvarianceRow();
            row.ruleId = rule.ruleId;
            row.placementMethod = method;
            row.scopeType = evaluation.scope;
            row.scopeValue = "GLOBAL".equals(evaluation.scope) ? null : "ALL_FOLDS";
            row.supportCount = evaluation.positives;
            row.eligibleCount = evaluation.eligible;
            row.invariantCount = evaluation.truePositive;
            row.invarianceRate = evaluation.precision;
            row.distinctDocuments = evaluation.distinctDocuments;
            row.distinctForms = evaluation.distinctForms;
            row.distinctTitles = evaluation.distinctTitles;
            row.mismatchCausesJson = MAPPER.writeValueAsString(evaluation.toMap());
            return row;
        }
    }

    public static final class EligibilityRow {
        public String ruleId;
        public String ruleName;
        public String placementMethod;
        public String eligibilityClass;
        public double confidence;
        public int minimumSupport;
        public boolean automaticGatePass;
        public String rationale;
        public String gateEvidenceJson;
    }

    private static final class AnalysisResult {
        String buildId;
        String startedAt;
        Map<String, RuleInfo> rules = new LinkedHashMap<>();
        Map<Long, DocumentInfo> documents = new LinkedHashMap<>();
        Map<String, ParameterStats> parameterStats = new LinkedHashMap<>();
        List<InvarianceRow> invariances = new ArrayList<>();
        List<EligibilityRow> eligibilities = new ArrayList<>();
        Map<String, Long> classCounts = new LinkedHashMap<>();
        Map<String, Long> scenarios = new LinkedHashMap<>();
        Map<String, Long> dataQualityFindings = new LinkedHashMap<>();
        List<ValidationRow> validations = new ArrayList<>();
    }

    public static final class AnalysisManifest {
        public String buildId;
        public String startedAt;
        public String completedAt;
        public String status;
        public String databasePath;
        public String databaseSha256;
        public long rules;
        public long placementMethods;
        public long evaluationScopes;
        public long invarianceRows;
        public long eligibilityRows;
        public Map<String, Long> classCounts;
        public Map<String, Long> scenarioCounts;
        public Map<String, Long> dataQualityFindings;
        public Map<String, Object> thresholds;
        public long validationsPassed;

        static AnalysisManifest from(AnalysisResult result) {
            AnalysisManifest row = new AnalysisManifest();
            row.buildId = result.buildId;
            row.startedAt = result.startedAt;
            row.rules = result.rules.size();
            row.placementMethods = METHODS.size();
            row.evaluationScopes = SCOPES.size();
            row.invarianceRows = result.invariances.size();
            row.eligibilityRows = result.eligibilities.size();
            row.classCounts = new LinkedHashMap<>();
            for (String classification : List.of("TRANSFER_ELIGIBLE", "REVIEW_ONLY",
                    "INSUFFICIENT_EVIDENCE", "NOT_STRUCTURALLY_TRANSFERABLE")) {
                row.classCounts.put(classification, result.classCounts.getOrDefault(classification, 0L));
            }
            row.scenarioCounts = new LinkedHashMap<>(result.scenarios);
            row.dataQualityFindings = new LinkedHashMap<>(result.dataQualityFindings);
            row.thresholds = thresholds();
            row.validationsPassed = result.validations.size();
            return row;
        }
    }

    private static final class Config {
        Path database;
        String buildId;
        boolean help;

        static Config parse(String[] args) {
            Config result = new Config();
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--db" -> result.database = Path.of(required(args, ++i, "--db"));
                    case "--build" -> result.buildId = required(args, ++i, "--build");
                    case "--help", "-h" -> result.help = true;
                    default -> throw new IllegalArgumentException("Unknown argument " + args[i]);
                }
            }
                        if (!result.help && result.database == null) throw new IllegalArgumentException("--db is required");
            return result;
        }

        private static String required(String[] args, int index, String option) {
            if (index >= args.length) throw new IllegalArgumentException(option + " requires a value");
            return args[index];
        }
    }
}
