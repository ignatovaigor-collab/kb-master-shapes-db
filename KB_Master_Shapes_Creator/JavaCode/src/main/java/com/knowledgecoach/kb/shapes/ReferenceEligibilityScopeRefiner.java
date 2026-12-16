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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Step 11.8A catalog reconciliation and transfer-scope-specific eligibility compiler. */
public final class ReferenceEligibilityScopeRefiner {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final List<String> SCOPES = List.of(
            "WITHIN_LINEAGE", "WITHIN_TITLE", "WITHIN_FAMILY", "CROSS_TITLE");
    private static final double AUTO_PRECISION = 0.99;
    private static final double AUTO_RECALL = 0.90;
    private static final double AUTO_F1 = 0.94;
    private static final double AUTO_COVERAGE = 0.50;
    private static final double REVIEW_PRECISION = 0.90;
    private static final int AUTO_POSITIVES = 10;
    private static final int AUTO_DOCUMENTS = 5;
    private static final int AUTO_FORMS = 3;

    private ReferenceEligibilityScopeRefiner() {}

    public static void main(String[] args) throws Exception {
        Config config = Config.parse(args);
        if (config.help) {
            System.out.println("Usage: ReferenceEligibilityScopeRefiner [--db <path>] [--build <id>] "
                    + "[--main-catalog <path>] [--expanded-catalog <path>] [--dependency-inventory <path>]");
            return;
        }
        Path databasePath = config.database.toAbsolutePath().normalize();
        ScopeResult result;
        try (InheritanceDatabase database = InheritanceDatabase.open(databasePath)) {
            String buildId = config.buildId == null ? onlyBuildId(databasePath) : config.buildId;
            database.requireMutableBuild(buildId);
            result = database.inTransaction(connection -> refine(connection, buildId, config));
            database.checkpointWal();
        }

        Path corpusRoot = databasePath.getParent();
        require(corpusRoot != null, "Database must have a parent directory");
        Path validationRoot = corpusRoot.resolve("staging").resolve(result.buildId).resolve("validation");
        Files.createDirectories(validationRoot);
        ScopeManifest manifest = ScopeManifest.from(result);
        manifest.completedAt = Instant.now().toString();
        manifest.status = "SCOPE_ELIGIBILITY_COMPLETE";
        manifest.databasePath = databasePath.toString();
        manifest.databaseSha256 = sha256(databasePath);
        Path manifestPath = validationRoot.resolve("reference_scope_eligibility_manifest.json");
        Path reportPath = validationRoot.resolve("reference_scope_eligibility_report.md");
        Path decisionsPath = validationRoot.resolve("rule_scope_eligibility.json");
        Path reconciliationPath = validationRoot.resolve("rule_catalog_reconciliation.json");
        MAPPER.writeValue(manifestPath.toFile(), manifest);
        MAPPER.writeValue(decisionsPath.toFile(), result.decisions);
        MAPPER.writeValue(reconciliationPath.toFile(), result.reconciliations);
        Files.writeString(reportPath, renderReport(manifest, result), StandardCharsets.UTF_8);

        System.out.println("Scope-aware eligibility " + manifest.status);
        System.out.println("  build:                 " + result.buildId);
        System.out.println("  scoped decisions:      " + result.decisions.size());
        System.out.println("  reconciliation rows:   " + result.reconciliations.size());
        for (String scope : SCOPES) {
            System.out.println("  " + scope + ": " + classSummary(result, scope));
        }
        System.out.println("  validations:           " + result.validations.size() + " passed");
        System.out.println("  report:                " + reportPath);
    }

    private static ScopeResult refine(Connection connection, String buildId, Config config)
            throws Exception {
        require("STAGING".equals(buildStatus(connection, buildId)),
                "Scope refinement requires a STAGING build");
        require(scalar(connection,
                "SELECT COUNT(*) FROM ref_build_validation WHERE build_id=? AND validation_name LIKE 'invariance_%' AND status='PASSED'",
                buildId) >= 7, "Step 11.8 invariance validations are incomplete");
        ScopeResult result = new ScopeResult();
        result.buildId = buildId;
        result.startedAt = Instant.now().toString();

        Map<String, CatalogRule> catalog = loadCatalogRules(connection, buildId);
        Map<String, HistoricalRule> historical = loadHistoricalRules(connection, buildId);
        String mainCatalog = read(config.mainCatalog);
        String expandedCatalog = read(config.expandedCatalog);
        String dependencyInventory = read(config.dependencyInventory);
        reconcile(catalog, historical, mainCatalog, expandedCatalog, dependencyInventory, result);

        Map<String, LineageSupport> lineageSupport = loadLineageSupportByRule(connection, buildId);
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT e.rule_id,e.placement_method,e.eligibility_class,e.confidence,
                       e.minimum_support,e.rationale,e.gate_evidence_json
                FROM ref_rule_transfer_eligibility e WHERE e.build_id=?
                ORDER BY e.rule_id,e.placement_method""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String ruleId = rows.getString(1);
                    String method = rows.getString(2);
                    JsonNode evidence = MAPPER.readTree(rows.getString(7));
                    for (String scope : SCOPES) {
                        result.decisions.add(classify(ruleId, method, scope, evidence,
                                catalog.containsKey(ruleId),
                                lineageSupport.getOrDefault(ruleId, LineageSupport.NONE)));
                    }
                }
            }
        }
        clear(connection, buildId);
        insertReconciliations(connection, buildId, result.reconciliations);
        insertDecisions(connection, buildId, result.decisions);
        validate(connection, result);
        return result;
    }

    private static Map<String, CatalogRule> loadCatalogRules(Connection connection, String buildId)
            throws SQLException {
        Map<String, CatalogRule> result = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT rule_id,rule_name,category_id,description_text
                FROM ref_rule_catalog_snapshot WHERE build_id=? ORDER BY rule_id""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) result.put(rows.getString(1), new CatalogRule(
                        rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4)));
            }
        }
        return result;
    }

    private static Map<String, HistoricalRule> loadHistoricalRules(Connection connection, String buildId)
            throws SQLException {
        Map<String, HistoricalRule> result = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT rule_id,MAX(rule_name),MAX(category_id),MAX(description_text),
                       COUNT(*),COUNT(DISTINCT document_id)
                FROM ref_rule_instance WHERE build_id=? GROUP BY rule_id ORDER BY rule_id""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) result.put(rows.getString(1), new HistoricalRule(
                        rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4),
                        rows.getLong(5), rows.getLong(6)));
            }
        }
        return result;
    }

    private static void reconcile(
            Map<String, CatalogRule> catalog, Map<String, HistoricalRule> historical,
            String mainCatalog, String expandedCatalog, String dependencyInventory,
            ScopeResult result) throws Exception {
        for (HistoricalRule rule : historical.values()) {
            if (catalog.containsKey(rule.ruleId)) continue;
            Reconciliation row = new Reconciliation();
            row.subjectRuleId = rule.ruleId;
            row.ruleName = rule.ruleName;
            row.issueType = "HISTORICAL_NOT_IN_CATALOG";
            row.decision = "CATALOG_ADDITION_CANDIDATE";
            row.confidence = dependencyInventory.contains(rule.ruleId) ? 0.99 : 0.85;
            row.recommendedAction = "Add the rule to the authoritative and expanded catalogs, "
                    + "regenerate the catalog snapshot, and retain its existing ID; do not alias it.";
            Map<String, Object> evidence = new LinkedHashMap<>();
            evidence.put("ruleName", rule.ruleName);
            evidence.put("categoryId", rule.categoryId);
            evidence.put("description", rule.description);
            evidence.put("historicalInstances", rule.instances);
            evidence.put("historicalDocuments", rule.documents);
            evidence.put("presentInMainCatalog", mainCatalog.contains(rule.ruleId));
            evidence.put("presentInExpandedCatalog", expandedCatalog.contains(rule.ruleId));
            evidence.put("presentInDependencyInventory", dependencyInventory.contains(rule.ruleId));
            AliasCandidate candidate = closest(rule.ruleName, catalog.values());
            evidence.put("closestCatalogName", candidate.name);
            evidence.put("closestCatalogRuleId", candidate.ruleId);
            evidence.put("nameTokenJaccard", candidate.score);
            evidence.put("aliasRejected", true);
            row.evidenceJson = MAPPER.writeValueAsString(evidence);
            result.reconciliations.add(row);
        }
        for (CatalogRule rule : catalog.values()) {
            if (historical.containsKey(rule.ruleId)) continue;
            Reconciliation row = new Reconciliation();
            row.subjectRuleId = rule.ruleId;
            row.catalogRuleId = rule.ruleId;
            row.ruleName = rule.ruleName;
            row.issueType = "CATALOG_WITHOUT_HISTORY";
            row.decision = "NO_HISTORICAL_EVIDENCE";
            row.confidence = 1.0;
            row.recommendedAction = "Keep the rule in the catalog, classify every transfer scope as "
                    + "insufficient evidence, and seek examples before detector or inheritance work.";
            Map<String, Object> evidence = new LinkedHashMap<>();
            evidence.put("ruleName", rule.ruleName);
            evidence.put("categoryId", rule.categoryId);
            evidence.put("description", rule.description);
            evidence.put("historicalInstances", 0);
            evidence.put("presentInMainCatalog", mainCatalog.contains(rule.ruleId));
            evidence.put("presentInExpandedCatalog", expandedCatalog.contains(rule.ruleId));
            evidence.put("presentInDependencyInventory", dependencyInventory.contains(rule.ruleId));
            row.evidenceJson = MAPPER.writeValueAsString(evidence);
            result.reconciliations.add(row);
        }
        result.reconciliations.sort(Comparator.comparing(row -> row.subjectRuleId));
    }

    private static Map<String, LineageSupport> loadLineageSupportByRule(
            Connection connection, String buildId)
            throws SQLException {
        Map<String, LineageSupport> result = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT s.rule_id,COUNT(DISTINCT e.lineage_edge_pk),
                       COUNT(DISTINCT e.lineage_id)
                FROM ref_document_lineage_edge e
                JOIN ref_rule_instance s ON s.build_id=e.build_id
                  AND s.document_id=e.parent_document_id
                JOIN ref_rule_instance t ON t.build_id=e.build_id
                  AND t.document_id=e.child_document_id AND t.rule_id=s.rule_id
                WHERE e.build_id=? AND e.resolution_status='CONFIRMED'
                GROUP BY s.rule_id""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) result.put(rows.getString(1),
                        new LineageSupport(rows.getInt(2), rows.getInt(3)));
            }
        }
        return result;
    }

    private static ScopeDecision classify(
            String ruleId, String method, String scope, JsonNode evidence,
            boolean inCatalog, LineageSupport lineageSupport) throws Exception {
        JsonNode global = evidence.path("global");
        JsonNode holdouts = evidence.path("holdouts");
        List<String> requiredHoldouts = switch (scope) {
            case "WITHIN_LINEAGE" -> List.of("LINEAGE_HOLDOUT");
            case "WITHIN_TITLE" -> List.of("DOCUMENT_HOLDOUT", "FORM_HOLDOUT");
            case "WITHIN_FAMILY" -> List.of("DOCUMENT_HOLDOUT", "FORM_HOLDOUT");
            case "CROSS_TITLE" -> List.of(
                    "DOCUMENT_HOLDOUT", "FORM_HOLDOUT", "TITLE_HOLDOUT");
            default -> throw new IllegalArgumentException(scope);
        };
        JsonNode primary = holdouts.path(requiredHoldouts.get(requiredHoldouts.size() - 1));
        boolean cellCapable = "CELL_PARAMETER".equals(method) || "CONTROL_PARAMETER".equals(method);
        long positives = global.path("positives").asLong();
        long documents = global.path("distinctDocuments").asLong();
        long forms = global.path("distinctForms").asLong();
        long titles = global.path("distinctTitles").asLong();
        double parameterRate = evidence.path("parameterCompleteness").path("completeRate").asDouble(0.0);
        boolean baseSupport = positives >= AUTO_POSITIVES && documents >= AUTO_DOCUMENTS;
        boolean scopeSupport = switch (scope) {
            case "WITHIN_LINEAGE" -> lineageSupport.pairs >= 2
                    && lineageSupport.lineages >= 2;
            case "WITHIN_TITLE", "WITHIN_FAMILY" -> forms >= AUTO_FORMS;
            case "CROSS_TITLE" -> forms >= AUTO_FORMS && titles >= 2;
            default -> false;
        };
        boolean globalQuality = metric(global, "precision") >= AUTO_PRECISION
                && metric(global, "recall") >= AUTO_RECALL
                && metric(global, "f1") >= AUTO_F1;
        boolean holdoutQuality = requiredHoldouts.stream().allMatch(name -> {
            JsonNode row = holdouts.path(name);
            return row.path("predicted").asLong() > 0
                    && metric(row, "precision") >= AUTO_PRECISION
                    && metric(row, "recall") >= AUTO_RECALL
                    && metric(row, "f1") >= AUTO_F1
                    && metric(row, "coverage") >= AUTO_COVERAGE;
        });
        boolean automatic = inCatalog && cellCapable && baseSupport && scopeSupport
                && globalQuality && holdoutQuality && parameterRate >= 1.0;
        boolean review = scopeSupport && primary.path("predicted").asLong() > 0
                && metric(primary, "precision") >= REVIEW_PRECISION
                && documents >= 2 && parameterRate >= 0.95;
        boolean poor = scopeSupport && global.path("eligible").asLong() >= 10 && positives >= 5
                && (metric(global, "precision") < REVIEW_PRECISION
                    || parameterRate < 0.95
                    || (primary.path("predicted").asLong() >= 5
                        && metric(primary, "precision") < REVIEW_PRECISION));
        String classification = automatic ? "TRANSFER_ELIGIBLE"
                : review ? "REVIEW_ONLY"
                : poor ? "NOT_STRUCTURALLY_TRANSFERABLE"
                : "INSUFFICIENT_EVIDENCE";

        ScopeDecision decision = new ScopeDecision();
        decision.ruleId = ruleId;
        decision.placementMethod = method;
        decision.transferScope = scope;
        decision.eligibilityClass = classification;
        decision.supportCount = positives;
        decision.precision = nullableMetric(primary, "precision");
        decision.recall = metric(primary, "recall");
        decision.f1 = metric(primary, "f1");
        decision.coverage = metric(primary, "coverage");
        decision.automaticGatePass = automatic;
        decision.confidence = confidence(global, primary, parameterRate, classification);
        decision.rationale = rationale(scope, classification, inCatalog, lineageSupport,
                cellCapable, baseSupport, scopeSupport, globalQuality, holdoutQuality,
                parameterRate, primary);
        Map<String, Object> gate = new LinkedHashMap<>();
        gate.put("scope", scope);
        gate.put("requiredHoldouts", requiredHoldouts);
        gate.put("primaryHoldout", requiredHoldouts.get(requiredHoldouts.size() - 1));
        gate.put("global", MAPPER.convertValue(global, Map.class));
        gate.put("primary", MAPPER.convertValue(primary, Map.class));
        gate.put("parameterCompleteness", parameterRate);
        gate.put("confirmedLineagePairsWithSameRule", lineageSupport.pairs);
        gate.put("independentLineagesWithSameRule", lineageSupport.lineages);
        gate.put("presentInCatalogSnapshot", inCatalog);
        gate.put("automaticGate", Map.of(
                "catalogPresent", inCatalog,
                "cellOrControlPlacement", cellCapable,
                "baseSupport", baseSupport,
                "scopeSupport", scopeSupport,
                "globalQuality", globalQuality,
                "requiredHoldoutsPass", holdoutQuality,
                "completeParameters", parameterRate >= 1.0,
                "passed", automatic));
        gate.put("thresholds", Map.of(
                "precision", AUTO_PRECISION, "recall", AUTO_RECALL,
                "f1", AUTO_F1, "coverage", AUTO_COVERAGE,
                "positives", AUTO_POSITIVES, "documents", AUTO_DOCUMENTS,
                "forms", AUTO_FORMS, "reviewPrecision", REVIEW_PRECISION));
        gate.put("humanApprovalRequired", true);
        decision.gateEvidenceJson = MAPPER.writeValueAsString(gate);
        return decision;
    }

    private static String rationale(
            String scope, String classification, boolean inCatalog,
            LineageSupport lineageSupport,
            boolean cellCapable, boolean baseSupport, boolean scopeSupport,
            boolean globalQuality, boolean holdoutQuality, double parameterRate,
            JsonNode primary) {
        if (!inCatalog) return "Historical rule is absent from the authoritative catalog snapshot; "
                + "catalog reconciliation is required before any transfer classification can be automatic.";
        return switch (classification) {
            case "TRANSFER_ELIGIBLE" -> "All " + scope + " cell/control, support, quality, "
                    + "parameter, and required holdout gates passed. Human approval remains mandatory.";
            case "REVIEW_ONLY" -> "The " + scope + " primary holdout supports analyst review, but "
                    + "automatic gates remain unmet: cell/control=" + cellCapable
                    + ", baseSupport=" + baseSupport + ", scopeSupport=" + scopeSupport
                    + ", globalQuality=" + globalQuality + ", holdouts=" + holdoutQuality
                    + ", parameterCompleteness=" + format(parameterRate)
                    + ", confirmedLineagePairs=" + lineageSupport.pairs
                    + ", independentLineages=" + lineageSupport.lineages + ".";
            case "NOT_STRUCTURALLY_TRANSFERABLE" -> "Adequate observations exist, but structural "
                    + "precision or parameter completeness is below the 90% review boundary for " + scope + ".";
            default -> "Independent evidence is insufficient for " + scope
                    + " (primary predictions=" + primary.path("predicted").asLong()
                    + ", scopeSupport=" + scopeSupport + ").";
        };
    }

    private static double confidence(
            JsonNode global, JsonNode primary, double parameterRate, String classification) {
        if (primary.path("predicted").asLong() == 0) return 0.0;
        double score = 0.25 * metric(global, "precision") + 0.15 * metric(global, "recall")
                + 0.25 * metric(primary, "precision") + 0.15 * metric(primary, "recall")
                + 0.10 * metric(primary, "coverage") + 0.10 * parameterRate;
        if ("INSUFFICIENT_EVIDENCE".equals(classification)) score *= 0.5;
        return Math.max(0.0, Math.min(1.0, score));
    }

    private static Double nullableMetric(JsonNode node, String name) {
        JsonNode value = node.get(name);
        return value == null || value.isNull() ? null : value.asDouble();
    }

    private static double metric(JsonNode node, String name) {
        Double value = nullableMetric(node, name);
        return value == null ? 0.0 : value;
    }

    private static void clear(Connection connection, String buildId) throws SQLException {
        for (String table : List.of("ref_rule_scope_eligibility", "ref_rule_catalog_reconciliation")) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM " + table + " WHERE build_id=?")) {
                statement.setString(1, buildId);
                statement.executeUpdate();
            }
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                DELETE FROM ref_build_validation WHERE build_id=?
                AND (validation_name LIKE 'scope_%' OR validation_name LIKE 'catalog_reconciliation_%')""")) {
            statement.setString(1, buildId);
            statement.executeUpdate();
        }
    }

    private static void insertReconciliations(
            Connection connection, String buildId, List<Reconciliation> rows) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_rule_catalog_reconciliation
                (build_id,subject_rule_id,catalog_rule_id,issue_type,decision,confidence,
                 recommended_action,evidence_json) VALUES (?,?,?,?,?,?,?,?)""")) {
            for (Reconciliation row : rows) {
                statement.setString(1, buildId);
                statement.setString(2, row.subjectRuleId);
                setString(statement, 3, row.catalogRuleId);
                statement.setString(4, row.issueType);
                statement.setString(5, row.decision);
                statement.setDouble(6, row.confidence);
                statement.setString(7, row.recommendedAction);
                statement.setString(8, row.evidenceJson);
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void insertDecisions(
            Connection connection, String buildId, List<ScopeDecision> rows) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_rule_scope_eligibility
                (build_id,rule_id,placement_method,transfer_scope,eligibility_class,confidence,
                 support_count,precision_value,recall_value,f1_value,coverage_value,rationale,
                 gate_evidence_json) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)""")) {
            for (ScopeDecision row : rows) {
                statement.setString(1, buildId);
                statement.setString(2, row.ruleId);
                statement.setString(3, row.placementMethod);
                statement.setString(4, row.transferScope);
                statement.setString(5, row.eligibilityClass);
                statement.setDouble(6, row.confidence);
                statement.setLong(7, row.supportCount);
                setDouble(statement, 8, row.precision);
                statement.setDouble(9, row.recall);
                statement.setDouble(10, row.f1);
                statement.setDouble(11, row.coverage);
                statement.setString(12, row.rationale);
                statement.setString(13, row.gateEvidenceJson);
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void validate(Connection connection, ScopeResult result) throws Exception {
        String buildId = result.buildId;
        long baseDecisions = scalar(connection,
                "SELECT COUNT(*) FROM ref_rule_transfer_eligibility WHERE build_id=?", buildId);
        long expectedDecisions = baseDecisions * SCOPES.size();
        addEqual(result, "scope_decision_census", expectedDecisions,
                scalar(connection, "SELECT COUNT(*) FROM ref_rule_scope_eligibility WHERE build_id=?", buildId));
        addEqual(result, "scope_distinct_scope_census", SCOPES.size(),
                scalar(connection, "SELECT COUNT(DISTINCT transfer_scope) FROM ref_rule_scope_eligibility WHERE build_id=?", buildId));
        addEqual(result, "scope_missing_cartesian_rows", 0, scalar(connection, """
                WITH scopes(value) AS (VALUES ('WITHIN_LINEAGE'),('WITHIN_TITLE'),('WITHIN_FAMILY'),('CROSS_TITLE'))
                SELECT COUNT(*) FROM ref_rule_transfer_eligibility b CROSS JOIN scopes s
                LEFT JOIN ref_rule_scope_eligibility e ON e.build_id=b.build_id
                  AND e.rule_id=b.rule_id AND e.placement_method=b.placement_method
                  AND e.transfer_scope=s.value
                WHERE b.build_id=? AND e.scope_eligibility_pk IS NULL""", buildId));
        addEqual(result, "scope_metric_bounds", 0, scalar(connection, """
                SELECT COUNT(*) FROM ref_rule_scope_eligibility WHERE build_id=? AND (
                  confidence<0 OR confidence>1 OR
                  (precision_value IS NOT NULL AND (precision_value<0 OR precision_value>1)) OR
                  recall_value<0 OR recall_value>1 OR f1_value<0 OR f1_value>1 OR
                  coverage_value<0 OR coverage_value>1)""", buildId));
        addEqual(result, "scope_automatic_gate_recheck", 0,
                result.decisions.stream().filter(row -> "TRANSFER_ELIGIBLE".equals(row.eligibilityClass)
                        && !row.automaticGatePass).count());
        addEqual(result, "scope_missing_catalog_not_automatic", 0, scalar(connection, """
                SELECT COUNT(*) FROM ref_rule_scope_eligibility e
                JOIN ref_rule_catalog_reconciliation r ON r.build_id=e.build_id
                  AND r.subject_rule_id=e.rule_id AND r.issue_type='HISTORICAL_NOT_IN_CATALOG'
                WHERE e.build_id=? AND e.eligibility_class='TRANSFER_ELIGIBLE'""", buildId));
        long confirmedLineageEdges = scalar(connection, """
                SELECT COUNT(*) FROM ref_document_lineage_edge
                WHERE build_id=? AND resolution_status='CONFIRMED'""", buildId);
        if (confirmedLineageEdges == 0) {
            addEqual(result, "scope_no_lineage_evidence_means_insufficient", 0, scalar(connection, """
                    SELECT COUNT(*) FROM ref_rule_scope_eligibility
                    WHERE build_id=? AND transfer_scope='WITHIN_LINEAGE'
                      AND eligibility_class<>'INSUFFICIENT_EVIDENCE'""", buildId));
        }
        long historicalMissing = scalar(connection, """
                SELECT COUNT(DISTINCT rule_id) FROM ref_rule_instance WHERE build_id=?
                  AND rule_id NOT IN (SELECT rule_id FROM ref_rule_catalog_snapshot WHERE build_id=?)""", buildId, buildId);
        long catalogWithoutHistory = scalar(connection, """
                SELECT COUNT(*) FROM ref_rule_catalog_snapshot WHERE build_id=?
                  AND rule_id NOT IN (SELECT rule_id FROM ref_rule_instance WHERE build_id=?)""", buildId, buildId);
        addEqual(result, "catalog_reconciliation_total", historicalMissing + catalogWithoutHistory,
                scalar(connection, "SELECT COUNT(*) FROM ref_rule_catalog_reconciliation WHERE build_id=?", buildId));
        addEqual(result, "catalog_reconciliation_historical_missing", historicalMissing, scalar(connection, """
                SELECT COUNT(*) FROM ref_rule_catalog_reconciliation WHERE build_id=?
                  AND issue_type='HISTORICAL_NOT_IN_CATALOG'
                  AND decision='CATALOG_ADDITION_CANDIDATE'""", buildId));
        addEqual(result, "catalog_reconciliation_no_history", catalogWithoutHistory, scalar(connection, """
                SELECT COUNT(*) FROM ref_rule_catalog_reconciliation WHERE build_id=?
                  AND issue_type='CATALOG_WITHOUT_HISTORY'
                  AND decision='NO_HISTORICAL_EVIDENCE'""", buildId));
        addEqual(result, "scope_foreign_key_check", 0, foreignKeyViolations(connection));
        addEqual(result, "scope_build_remains_staging_inactive", 1, scalar(connection, """
                SELECT COUNT(*) FROM ref_build WHERE build_id=? AND status='STAGING' AND active_flag=0""", buildId));

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_build_validation
                (build_id,validation_name,status,expected_count,actual_count,detail_text)
                VALUES (?,?, 'PASSED', ?, ?, ?)
                ON CONFLICT(build_id,validation_name) DO UPDATE SET
                  status=excluded.status,expected_count=excluded.expected_count,
                  actual_count=excluded.actual_count,detail_text=excluded.detail_text,
                  validated_at=CURRENT_TIMESTAMP""")) {
            for (Validation row : result.validations) {
                statement.setString(1, buildId);
                statement.setString(2, row.name);
                statement.setLong(3, row.expected);
                statement.setLong(4, row.actual);
                statement.setString(5, "Step 11.8A scoped-eligibility and reconciliation gate");
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void addEqual(ScopeResult result, String name, long expected, long actual) {
        require(expected == actual, name + " expected " + expected + " but found " + actual);
        result.validations.add(new Validation(name, expected, actual));
    }

    private static long foreignKeyViolations(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("PRAGMA foreign_key_check")) {
            long count = 0;
            while (rows.next()) count++;
            return count;
        }
    }

    private static String renderReport(ScopeManifest manifest, ScopeResult result) {
        StringBuilder report = new StringBuilder();
        report.append("# Step 11.8A scope-aware eligibility and catalog reconciliation\n\n")
                .append("- **Build:** `").append(manifest.buildId).append("`\n")
                .append("- **Status:** `").append(manifest.status).append("`\n")
                .append("- **Completed:** `").append(manifest.completedAt).append("`\n")
                .append("- **Database SHA-256:** `").append(manifest.databaseSha256).append("`\n")
                .append("- **Build state:** `STAGING`, inactive\n\n")
                .append("## Scope decisions\n\n")
                .append("| Scope | Transfer | Review | Insufficient | Not transferable |\n")
                .append("|---|---:|---:|---:|---:|\n");
        for (String scope : SCOPES) {
            Map<String, Long> counts = classCounts(result, scope);
            report.append("| ").append(scope).append(" | ")
                    .append(counts.getOrDefault("TRANSFER_ELIGIBLE", 0L)).append(" | ")
                    .append(counts.getOrDefault("REVIEW_ONLY", 0L)).append(" | ")
                    .append(counts.getOrDefault("INSUFFICIENT_EVIDENCE", 0L)).append(" | ")
                    .append(counts.getOrDefault("NOT_STRUCTURALLY_TRANSFERABLE", 0L)).append(" |\n");
        }
        report.append("\nEach scope applies only its relevant holdouts. `WITHIN_LINEAGE` uses only ")
                .append("confirmed prior/parent-version edges and requires at least two edges across two ")
                .append("independent lineages containing the same rule. Ordinary form associations, equal ")
                .append("form codes, normalized titles, hashes, and table signatures do not count as lineage. ")
                .append("`CROSS_TITLE` retains the title holdout and two-title requirement.\n\n")
                .append("## Catalog reconciliation\n\n")
                .append("| Rule | Name | Issue | Decision |\n|---|---|---|---|\n");
        for (Reconciliation row : result.reconciliations) {
            report.append("| `").append(row.subjectRuleId).append("` | ")
                    .append(escape(row.ruleName)).append(" | ").append(row.issueType)
                    .append(" | ").append(row.decision).append(" |\n");
        }
        long historicalOnly = result.reconciliations.stream()
                .filter(row -> "HISTORICAL_NOT_IN_CATALOG".equals(row.issueType)).count();
        long catalogOnly = result.reconciliations.size() - historicalOnly;
        report.append("\nThe ").append(historicalOnly).append(" historical-only IDs occur in real assignments but not ")
                .append("in the catalog. No alias was inferred. They must be added to the catalog using their ")
                .append("existing IDs. The ").append(catalogOnly).append(" catalog-only rules remain valid definitions ")
                .append("with no empirical support in this corpus.\n\n")
                .append("## Strongest scope-specific review signals\n\n")
                .append("| Rule | Method | Scope | Confidence |\n|---|---|---|---:|\n");
        result.decisions.stream().filter(row -> "REVIEW_ONLY".equals(row.eligibilityClass)
                        && ("CELL_PARAMETER".equals(row.placementMethod)
                            || "CONTROL_PARAMETER".equals(row.placementMethod)))
                .sorted(Comparator.comparingDouble((ScopeDecision row) -> row.confidence).reversed())
                .limit(12).forEach(row -> report.append("| `").append(row.ruleId).append("` | ")
                        .append(row.placementMethod).append(" | ").append(row.transferScope)
                        .append(" | ").append(format(row.confidence)).append(" |\n"));
        report.append("\nNo scoped decision activates inheritance. Step 11.9 and human approval remain required.\n")
                .append("\nValidation gates passed: **").append(manifest.validationsPassed).append("**.\n");
        return report.toString();
    }

    private static String classSummary(ScopeResult result, String scope) {
        Map<String, Long> counts = classCounts(result, scope);
        return "TRANSFER=" + counts.getOrDefault("TRANSFER_ELIGIBLE", 0L)
                + ", REVIEW=" + counts.getOrDefault("REVIEW_ONLY", 0L)
                + ", INSUFFICIENT=" + counts.getOrDefault("INSUFFICIENT_EVIDENCE", 0L)
                + ", NOT_TRANSFERABLE=" + counts.getOrDefault("NOT_STRUCTURALLY_TRANSFERABLE", 0L);
    }

    private static Map<String, Long> classCounts(ScopeResult result, String scope) {
        Map<String, Long> counts = new TreeMap<>();
        result.decisions.stream().filter(row -> scope.equals(row.transferScope))
                .forEach(row -> counts.merge(row.eligibilityClass, 1L, Long::sum));
        return counts;
    }

    private static AliasCandidate closest(String name, Iterable<CatalogRule> catalog) {
        AliasCandidate best = new AliasCandidate(null, null, 0.0);
        Set<String> left = tokens(name);
        for (CatalogRule rule : catalog) {
            Set<String> right = tokens(rule.ruleName);
            Set<String> intersection = new LinkedHashSet<>(left);
            intersection.retainAll(right);
            Set<String> union = new LinkedHashSet<>(left);
            union.addAll(right);
            double score = union.isEmpty() ? 0.0 : (double) intersection.size() / union.size();
            if (score > best.score) best = new AliasCandidate(rule.ruleId, rule.ruleName, score);
        }
        return best;
    }

    private static Set<String> tokens(String value) {
        Set<String> result = new LinkedHashSet<>();
        if (value != null) for (String token : value.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (!token.isBlank()) result.add(token);
        }
        return result;
    }

    private static String read(Path path) throws Exception {
        require(Files.isRegularFile(path), "Missing reconciliation source " + path);
        return Files.readString(path, StandardCharsets.UTF_8);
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

    private static long scalar(Connection connection, String sql, String... parameters)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) statement.setString(i + 1, parameters[i]);
            try (ResultSet rows = statement.executeQuery()) { return rows.next() ? rows.getLong(1) : 0; }
        }
    }

    private static void setString(PreparedStatement statement, int index, String value)
            throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.VARCHAR);
        else statement.setString(index, value);
    }

    private static void setDouble(PreparedStatement statement, int index, Double value)
            throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.REAL);
        else statement.setDouble(index, value);
    }

    private static String escape(String value) { return value == null ? "" : value.replace("|", "\\|"); }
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

    private record CatalogRule(String ruleId, String ruleName, String categoryId, String description) {}
    private record HistoricalRule(String ruleId, String ruleName, String categoryId,
                                  String description, long instances, long documents) {}
    private record AliasCandidate(String ruleId, String name, double score) {}
    private record LineageSupport(int pairs, int lineages) {
        private static final LineageSupport NONE = new LineageSupport(0, 0);
    }
    private record Validation(String name, long expected, long actual) {}

    public static final class Reconciliation {
        public String subjectRuleId;
        public String catalogRuleId;
        public String ruleName;
        public String issueType;
        public String decision;
        public double confidence;
        public String recommendedAction;
        public String evidenceJson;
    }

    public static final class ScopeDecision {
        public String ruleId;
        public String placementMethod;
        public String transferScope;
        public String eligibilityClass;
        public double confidence;
        public long supportCount;
        public Double precision;
        public double recall;
        public double f1;
        public double coverage;
        public boolean automaticGatePass;
        public String rationale;
        public String gateEvidenceJson;
    }

    private static final class ScopeResult {
        String buildId;
        String startedAt;
        List<Reconciliation> reconciliations = new ArrayList<>();
        List<ScopeDecision> decisions = new ArrayList<>();
        List<Validation> validations = new ArrayList<>();
    }

    public static final class ScopeManifest {
        public String buildId;
        public String startedAt;
        public String completedAt;
        public String status;
        public String databasePath;
        public String databaseSha256;
        public long scopeDecisions;
        public long reconciliationRows;
        public Map<String, Map<String, Long>> scopeClassCounts;
        public long validationsPassed;

        static ScopeManifest from(ScopeResult result) {
            ScopeManifest row = new ScopeManifest();
            row.buildId = result.buildId;
            row.startedAt = result.startedAt;
            row.scopeDecisions = result.decisions.size();
            row.reconciliationRows = result.reconciliations.size();
            row.scopeClassCounts = new LinkedHashMap<>();
            for (String scope : SCOPES) {
                Map<String, Long> counts = new LinkedHashMap<>();
                Map<String, Long> observed = classCounts(result, scope);
                for (String classification : List.of("TRANSFER_ELIGIBLE", "REVIEW_ONLY",
                        "INSUFFICIENT_EVIDENCE", "NOT_STRUCTURALLY_TRANSFERABLE")) {
                    counts.put(classification, observed.getOrDefault(classification, 0L));
                }
                row.scopeClassCounts.put(scope, counts);
            }
            row.validationsPassed = result.validations.size();
            return row;
        }
    }

    private static final class Config {
        Path database;
        String buildId;
        Path mainCatalog;
        Path expandedCatalog;
        Path dependencyInventory;
        boolean help;

        static Config parse(String[] args) {
            Config result = new Config();
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--db" -> result.database = Path.of(required(args, ++i, "--db"));
                    case "--build" -> result.buildId = required(args, ++i, "--build");
                    case "--main-catalog" -> result.mainCatalog = Path.of(required(args, ++i, "--main-catalog"));
                    case "--expanded-catalog" -> result.expandedCatalog = Path.of(required(args, ++i, "--expanded-catalog"));
                    case "--dependency-inventory" -> result.dependencyInventory = Path.of(required(args, ++i, "--dependency-inventory"));
                    case "--help", "-h" -> result.help = true;
                    default -> throw new IllegalArgumentException("Unknown argument " + args[i]);
                }
            }
                        if (!result.help && result.database == null) throw new IllegalArgumentException("--db is required");
            if (!result.help && (result.mainCatalog == null || result.expandedCatalog == null || result.dependencyInventory == null)) throw new IllegalArgumentException("--main-catalog, --expanded-catalog and --dependency-inventory are required");
            return result;
        }

        private static String required(String[] args, int index, String option) {
            if (index >= args.length) throw new IllegalArgumentException(option + " requires a value");
            return args[index];
        }
    }
}
