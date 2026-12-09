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
import java.util.function.Function;

/** Step 11.8C leakage-resistant eligibility at individual transfer-recipe grain. */
public final class ReferenceRecipeEligibilityAnalyzer {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final List<String> SCOPES = List.of(
            "WITHIN_LINEAGE", "WITHIN_TITLE", "WITHIN_FAMILY", "CROSS_TITLE");
    private static final double TEMPLATE_RATE_THRESHOLD = 0.95;
    private static final int MIN_TRAINING_POSITIVES = 2;
    private static final double AUTO_PRECISION = 0.99;
    private static final double AUTO_RECALL = 0.90;
    private static final double AUTO_F1 = 0.94;
    private static final double AUTO_COVERAGE = 0.50;
    private static final double REVIEW_PRECISION = 0.90;
    private static final int AUTO_POSITIVES = 10;
    private static final int AUTO_DOCUMENTS = 5;
    private static final int AUTO_FORMS = 3;

    private ReferenceRecipeEligibilityAnalyzer() {}

    public static void main(String[] args) throws Exception {
        Config config = Config.parse(args);
        if (config.help) {
            System.out.println("Usage: ReferenceRecipeEligibilityAnalyzer [--db <path>] [--build <id>]");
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
        Manifest manifest = Manifest.from(result);
        manifest.completedAt = Instant.now().toString();
        manifest.status = "RECIPE_ELIGIBILITY_COMPLETE";
        manifest.databasePath = databasePath.toString();
        manifest.databaseSha256 = sha256(databasePath);
        Path manifestPath = validationRoot.resolve("reference_recipe_eligibility_manifest.json");
        Path reportPath = validationRoot.resolve("reference_recipe_eligibility_report.md");
        Path eligiblePath = validationRoot.resolve("transfer_eligible_recipes.json");
        Path reviewPath = validationRoot.resolve("review_only_recipes.json");
        MAPPER.writeValue(manifestPath.toFile(), manifest);
        MAPPER.writeValue(eligiblePath.toFile(), result.decisions.stream()
                .filter(row -> "TRANSFER_ELIGIBLE".equals(row.eligibilityClass)).toList());
        MAPPER.writeValue(reviewPath.toFile(), result.decisions.stream()
                .filter(row -> "REVIEW_ONLY".equals(row.eligibilityClass)).toList());
        Files.writeString(reportPath, renderReport(manifest, result), StandardCharsets.UTF_8);

        System.out.println("Recipe eligibility " + manifest.status);
        System.out.println("  build:                 " + result.buildId);
        System.out.println("  recipes:               " + result.recipes.size());
        System.out.println("  scoped decisions:      " + result.decisions.size());
        for (String scope : SCOPES) {
            System.out.println("  " + scope + ": " + classSummary(result, scope));
        }
        System.out.println("  validations:           " + result.validations.size() + " passed");
        System.out.println("  report:                " + reportPath);
    }

    private static AnalysisResult analyze(Connection connection, String buildId) throws Exception {
        require("STAGING".equals(buildStatus(connection, buildId)),
                "Recipe eligibility requires a STAGING build");
        require(scalar(connection, """
                SELECT COUNT(*) FROM ref_build_validation
                WHERE build_id=? AND validation_name LIKE 'template_%' AND status='PASSED'""", buildId) == 14,
                "Step 11.7 template validations are incomplete");
        require(scalar(connection, """
                SELECT COUNT(*) FROM ref_build_validation
                WHERE build_id=? AND validation_name='scope_no_lineage_evidence_means_insufficient'
                  AND status='PASSED'""", buildId) == 1,
                "Corrected Step 11.8A scope validation is incomplete");

        AnalysisResult result = new AnalysisResult();
        result.buildId = buildId;
        result.startedAt = Instant.now().toString();
        Map<Long, DocumentInfo> documents = loadDocuments(connection, buildId);
        loadExplicitLineages(connection, buildId, documents);
        Map<String, Occurrence> occurrences = loadOccurrences(connection, buildId, documents);
        Map<Long, InstanceInfo> instances = loadInstances(connection, buildId, documents);
        Set<String> catalogRules = loadCatalogRules(connection, buildId);
        Map<String, String> ruleWideClasses = loadRuleWideClasses(connection, buildId);

        loadTableRecipes(connection, buildId, occurrences, instances, result.recipes);
        loadCellAndControlRecipes(connection, buildId, occurrences, instances, result.recipes);
        loadCompleteParameterRecipes(instances, result.recipes);
        result.recipes.sort(Comparator.comparing((Recipe row) -> row.recipeType)
                .thenComparing(row -> row.ruleId).thenComparing(row -> row.recipeKey));

        for (Recipe recipe : result.recipes) {
            recipe.global = globalEvaluation(recipe.observations);
            recipe.parameterCompleteRate = parameterCompleteRate(recipe.instancePks, instances);
            recipe.catalogPresent = catalogRules.contains(recipe.ruleId);
            recipe.metrics.put("DOCUMENT_HOLDOUT", binaryHoldout(recipe.observations,
                    row -> Long.toString(row.document.documentId), MIN_TRAINING_POSITIVES));
            recipe.metrics.put("FORM_HOLDOUT", binaryHoldout(recipe.observations,
                    row -> row.document.form, MIN_TRAINING_POSITIVES));
            recipe.metrics.put("TITLE_HOLDOUT", binaryHoldout(recipe.observations,
                    row -> row.document.title, MIN_TRAINING_POSITIVES));
            recipe.metrics.put("LINEAGE_HOLDOUT", lineageHoldout(recipe.observations));
            for (String scope : SCOPES) {
                Decision decision = classify(recipe, scope,
                        ruleWideClasses.getOrDefault(ruleWideKey(recipe.ruleId, recipe.recipeType, scope),
                                "UNAVAILABLE"));
                result.decisions.add(decision);
                result.classCounts.computeIfAbsent(scope, ignored -> new TreeMap<>())
                        .merge(decision.eligibilityClass, 1L, Long::sum);
            }
        }

        clear(connection, buildId);
        insert(connection, buildId, result);
        validate(connection, result);
        return result;
    }

    private static Map<Long, DocumentInfo> loadDocuments(Connection connection, String buildId)
            throws SQLException {
        Map<Long, DocumentInfo> result = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT document_id,source_title,form_code,family
                FROM ref_document WHERE build_id=? ORDER BY document_id""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    DocumentInfo row = new DocumentInfo();
                    row.documentId = rows.getLong(1);
                    row.title = rows.getString(2);
                    row.form = rows.getString(3);
                    row.family = rows.getString(4);
                    result.put(row.documentId, row);
                }
            }
        }
        return result;
    }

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
                    String lineage = rows.getString(1);
                    assignLineage(documents, rows.getLong(2), lineage);
                    assignLineage(documents, rows.getLong(3), lineage);
                }
            }
        }
    }

    private static void assignLineage(
            Map<Long, DocumentInfo> documents, long documentId, String lineage) {
        DocumentInfo document = documents.get(documentId);
        require(document != null, "Unknown lineage document " + documentId);
        require(document.lineage == null || document.lineage.equals(lineage),
                "Document " + documentId + " belongs to multiple lineages");
        document.lineage = lineage;
    }

    private static Map<String, Occurrence> loadOccurrences(
            Connection connection, String buildId, Map<Long, DocumentInfo> documents)
            throws SQLException {
        Map<String, Occurrence> result = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT shape_id,document_id,table_object_pk FROM ref_table_shape_source
                WHERE build_id=? ORDER BY shape_id,document_id,table_object_pk""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    Occurrence row = new Occurrence();
                    row.shapeId = rows.getString(1);
                    row.document = documents.get(rows.getLong(2));
                    row.key = rows.getLong(2) + ":" + rows.getLong(3);
                    require(row.document != null, "Unknown occurrence document " + rows.getLong(2));
                    result.put(row.key, row);
                }
            }
        }
        require(result.size() == scalar(connection, "SELECT COUNT(*) FROM ref_table_shape_source WHERE build_id=?", buildId),
                "Table occurrence census differs from ref_table_shape_source; found " + result.size());
        return result;
    }

    private static Map<Long, InstanceInfo> loadInstances(
            Connection connection, String buildId, Map<Long, DocumentInfo> documents)
            throws SQLException {
        Map<Long, InstanceInfo> result = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT r.rule_instance_pk,r.rule_id,r.rule_name,r.document_id,
                       p.parameter_pk,p.parameter_role,p.parameter_name,p.resolution_status,
                       p.input_type,o.object_type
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
                    InstanceInfo instance = result.computeIfAbsent(instancePk, ignored -> {
                        InstanceInfo value = new InstanceInfo();
                        value.instancePk = instancePk;
                        try {
                            value.ruleId = rows.getString(2);
                            value.ruleName = rows.getString(3);
                            value.document = documents.get(rows.getLong(4));
                        } catch (SQLException error) {
                            throw new IllegalStateException(error);
                        }
                        return value;
                    });
                    Long parameterPk = nullableLong(rows, 5);
                    if (parameterPk == null) continue;
                    instance.parameterPks.add(parameterPk);
                    String role = first(rows.getString(6), rows.getString(7), "unspecified");
                    String resolution = rows.getString(8);
                    String descriptor = role + "|" + granularity(resolution, rows.getString(10))
                            + "|" + nullToEmpty(rows.getString(9));
                    instance.descriptors.add(descriptor);
                    if ("EXTERNAL_UNRESOLVED".equals(resolution)) instance.complete = false;
                }
            }
        }
        for (InstanceInfo instance : result.values()) {
            require(instance.document != null, "Unknown instance document " + instance.instancePk);
            instance.template = templateSignature(instance.descriptors);
        }
        return result;
    }

    private static Set<String> loadCatalogRules(Connection connection, String buildId)
            throws SQLException {
        Set<String> result = new LinkedHashSet<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT rule_id FROM ref_rule_catalog_snapshot WHERE build_id=? ORDER BY rule_id")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) result.add(rows.getString(1));
            }
        }
        return result;
    }

    private static Map<String, String> loadRuleWideClasses(Connection connection, String buildId)
            throws SQLException {
        Map<String, String> result = new HashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT e.rule_id,e.placement_method,e.transfer_scope,e.eligibility_class
                FROM ref_rule_scope_eligibility e WHERE e.build_id=?""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) result.put(rows.getString(1) + "|" + rows.getString(2)
                        + "|" + rows.getString(3), rows.getString(4));
            }
        }
        return result;
    }

    private static void loadTableRecipes(
            Connection connection, String buildId, Map<String, Occurrence> occurrences,
            Map<Long, InstanceInfo> instances, List<Recipe> target) throws Exception {
        Map<String, String> instanceRuleNames = instanceRuleNames(instances);
        Map<String, List<Occurrence>> byShape = new HashMap<>();
        for (Occurrence occurrence : occurrences.values()) {
            byShape.computeIfAbsent(occurrence.shapeId, ignored -> new ArrayList<>()).add(occurrence);
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT r.shape_id,r.rule_id,c.rule_name,
                       r.evidence_json
                FROM ref_table_shape_rule r
                LEFT JOIN ref_rule_catalog_snapshot c ON c.build_id=r.build_id AND c.rule_id=r.rule_id
                WHERE r.build_id=? ORDER BY r.shape_id,r.rule_id""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String shapeId = rows.getString(1);
                    String ruleId = rows.getString(2);
                    JsonNode evidence = MAPPER.readTree(rows.getString(4));
                    Set<String> assigned = stringSet(evidence, "assignedOccurrenceKeys");
                    Recipe recipe = new Recipe();
                    recipe.recipeType = "TABLE_SHAPE";
                    recipe.ruleId = ruleId;
                    recipe.ruleName = first(rows.getString(3), instanceRuleNames.get(ruleId),
                            "Unknown rule");
                    recipe.sourceShapeId = shapeId;
                    recipe.recipeKey = "table|" + shapeId + "|" + ruleId;
                    recipe.instancePks.addAll(longSet(evidence, "ruleInstancePks"));
                    for (Occurrence occurrence : byShape.getOrDefault(shapeId, List.of())) {
                        recipe.observations.add(new Observation(occurrence.key, occurrence.document,
                                assigned.contains(occurrence.key)));
                    }
                    require(!recipe.observations.isEmpty(), "Table recipe has no occurrences " + recipe.recipeKey);
                    target.add(recipe);
                }
            }
        }
    }

    private static void loadCellAndControlRecipes(
            Connection connection, String buildId, Map<String, Occurrence> occurrences,
            Map<Long, InstanceInfo> instances, List<Recipe> target) throws Exception {
        Map<String, String> instanceRuleNames = instanceRuleNames(instances);
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT a.anchor_id,a.shape_id,a.table_cell_ordinal,a.control_signature,
                       a.raw_anchor_json,r.rule_id,r.parameter_role,r.raw_evidence_json,
                        c.rule_name
                FROM ref_cell_anchor a JOIN ref_cell_anchor_rule r
                  ON r.build_id=a.build_id AND r.anchor_id=a.anchor_id
                LEFT JOIN ref_rule_catalog_snapshot c ON c.build_id=r.build_id AND c.rule_id=r.rule_id
                WHERE a.build_id=? AND a.table_cell_ordinal IS NOT NULL
                ORDER BY a.anchor_id,r.rule_id,r.parameter_role""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String anchorId = rows.getString(1);
                    String shapeId = rows.getString(2);
                    String controlSignature = rows.getString(4);
                    JsonNode anchorEvidence = MAPPER.readTree(rows.getString(5));
                    String ruleId = rows.getString(6);
                    String role = rows.getString(7);
                    JsonNode assignmentEvidence = MAPPER.readTree(rows.getString(8));
                    Set<String> eligible = stringSet(anchorEvidence, "eligibleOccurrenceKeys");
                    Set<String> assigned = stringSet(assignmentEvidence, "assignedOccurrenceKeys");
                    Recipe cell = new Recipe();
                    cell.recipeType = "CELL_PARAMETER";
                    cell.ruleId = ruleId;
                    cell.ruleName = first(rows.getString(9), instanceRuleNames.get(ruleId),
                            "Unknown rule");
                    cell.sourceShapeId = shapeId;
                    cell.sourceAnchorId = anchorId;
                    cell.parameterRole = role;
                    cell.recipeKey = "cell|" + anchorId + "|" + ruleId + "|" + role;
                    cell.instancePks.addAll(longSet(assignmentEvidence, "ruleInstancePks"));
                    addObservations(cell, eligible, assigned, occurrences);
                    target.add(cell);

                    boolean hasControl = controlSignature != null && !controlSignature.isBlank()
                            && !"none".equalsIgnoreCase(controlSignature);
                    if (hasControl) {
                        Recipe control = cell.copyIdentity();
                        control.recipeType = "CONTROL_PARAMETER";
                        control.controlSignature = controlSignature;
                        control.controlStable = anchorEvidence.path("controlVariants").size() <= 1;
                        control.recipeKey = "control|" + anchorId + "|" + ruleId + "|" + role
                                + "|" + controlSignature;
                        control.observations.addAll(cell.observations);
                        target.add(control);
                    }
                }
            }
        }
    }

    private static Map<String, String> instanceRuleNames(Map<Long, InstanceInfo> instances) {
        Map<String, String> result = new HashMap<>();
        for (InstanceInfo instance : instances.values()) {
            if (instance.ruleId != null && instance.ruleName != null && !instance.ruleName.isBlank()) {
                result.putIfAbsent(instance.ruleId, instance.ruleName);
            }
        }
        return result;
    }

    private static void addObservations(
            Recipe recipe, Set<String> eligible, Set<String> assigned,
            Map<String, Occurrence> occurrences) {
        require(!eligible.isEmpty(), "Recipe has no eligible occurrences " + recipe.recipeKey);
        for (String key : eligible) {
            Occurrence occurrence = occurrences.get(key);
            require(occurrence != null, "Unknown recipe occurrence " + key);
            recipe.observations.add(new Observation(key, occurrence.document, assigned.contains(key)));
        }
    }

    private static void loadCompleteParameterRecipes(
            Map<Long, InstanceInfo> instances, List<Recipe> target) throws Exception {
        Map<String, List<InstanceInfo>> byRule = new LinkedHashMap<>();
        for (InstanceInfo instance : instances.values()) {
            byRule.computeIfAbsent(instance.ruleId, ignored -> new ArrayList<>()).add(instance);
        }
        for (Map.Entry<String, List<InstanceInfo>> ruleEntry : byRule.entrySet()) {
            Map<String, List<InstanceInfo>> byTemplate = new LinkedHashMap<>();
            for (InstanceInfo instance : ruleEntry.getValue()) {
                byTemplate.computeIfAbsent(instance.template, ignored -> new ArrayList<>()).add(instance);
            }
            for (Map.Entry<String, List<InstanceInfo>> templateEntry : byTemplate.entrySet()) {
                Recipe recipe = new Recipe();
                recipe.recipeType = "COMPLETE_PARAMETER_SET";
                recipe.ruleId = ruleEntry.getKey();
                recipe.ruleName = first(ruleEntry.getValue().get(0).ruleName, "Unknown rule");
                recipe.parameterTemplateSignature = templateEntry.getKey();
                recipe.recipeKey = "parameters|" + recipe.ruleId + "|"
                        + sha256Text(templateEntry.getKey()).substring(0, 24);
                Set<Long> positives = new LinkedHashSet<>();
                for (InstanceInfo instance : templateEntry.getValue()) {
                    positives.add(instance.instancePk);
                    recipe.instancePks.add(instance.instancePk);
                }
                for (InstanceInfo instance : ruleEntry.getValue()) {
                    recipe.observations.add(new Observation(Long.toString(instance.instancePk),
                            instance.document, positives.contains(instance.instancePk)));
                }
                target.add(recipe);
            }
        }
    }

    private static Evaluation globalEvaluation(List<Observation> observations) {
        long positives = observations.stream().filter(row -> row.positive).count();
        Evaluation result = Evaluation.base(positives, observations.size());
        result.truePositive = positives;
        result.falsePositive = observations.size() - positives;
        result.predicted = observations.size();
        return result.finish();
    }

    private static Evaluation binaryHoldout(
            List<Observation> observations, Function<Observation, String> foldFunction,
            int minimumTrainingPositives) {
        Evaluation result = Evaluation.base(observations.stream().filter(row -> row.positive).count(),
                observations.size());
        if (observations.isEmpty()) return result.finish();
        Map<String, Counts> folds = new LinkedHashMap<>();
        Counts total = new Counts();
        for (Observation observation : observations) {
            total.add(observation.positive);
            folds.computeIfAbsent(foldFunction.apply(observation), ignored -> new Counts())
                    .add(observation.positive);
        }
        for (Counts test : folds.values()) {
            int trainingPositive = total.positive - test.positive;
            int trainingEligible = total.eligible - test.eligible;
            boolean supported = trainingPositive >= minimumTrainingPositives;
            boolean stable = trainingEligible > 0
                    && (double) trainingPositive / trainingEligible >= TEMPLATE_RATE_THRESHOLD;
            if (supported && stable) {
                result.truePositive += test.positive;
                result.falsePositive += test.eligible - test.positive;
                result.predicted += test.eligible;
            } else {
                result.abstainedPositive += test.positive;
                result.abstainedNegative += test.eligible - test.positive;
            }
        }
        return result.finish();
    }

    private static Evaluation lineageHoldout(List<Observation> observations) {
        List<Observation> lineageRows = observations.stream()
                .filter(row -> row.document.lineage != null).toList();
        Evaluation result = Evaluation.base(lineageRows.stream().filter(row -> row.positive).count(),
                lineageRows.size());
        if (lineageRows.isEmpty()) return result.finish();
        Map<String, List<Observation>> byLineage = new LinkedHashMap<>();
        for (Observation row : lineageRows) {
            byLineage.computeIfAbsent(row.document.lineage, ignored -> new ArrayList<>()).add(row);
        }
        for (List<Observation> lineage : byLineage.values()) {
            Map<Long, List<Observation>> byDocument = new LinkedHashMap<>();
            for (Observation row : lineage) {
                byDocument.computeIfAbsent(row.document.documentId, ignored -> new ArrayList<>()).add(row);
            }
            if (byDocument.size() < 2) {
                result.abstainedPositive += lineage.stream().filter(row -> row.positive).count();
                result.abstainedNegative += lineage.stream().filter(row -> !row.positive).count();
                continue;
            }
            Counts total = new Counts();
            for (Observation row : lineage) total.add(row.positive);
            for (List<Observation> fold : byDocument.values()) {
                Counts test = new Counts();
                for (Observation row : fold) test.add(row.positive);
                int trainingPositive = total.positive - test.positive;
                int trainingEligible = total.eligible - test.eligible;
                boolean supported = trainingPositive >= 1;
                boolean stable = trainingEligible > 0
                        && (double) trainingPositive / trainingEligible >= TEMPLATE_RATE_THRESHOLD;
                if (supported && stable) {
                    result.truePositive += test.positive;
                    result.falsePositive += test.eligible - test.positive;
                    result.predicted += test.eligible;
                } else {
                    result.abstainedPositive += test.positive;
                    result.abstainedNegative += test.eligible - test.positive;
                }
            }
        }
        return result.finish();
    }

    private static Decision classify(Recipe recipe, String scope, String ruleWideClass)
            throws Exception {
        List<String> requiredMetrics = switch (scope) {
            case "WITHIN_LINEAGE" -> List.of("LINEAGE_HOLDOUT");
            case "WITHIN_TITLE", "WITHIN_FAMILY" -> List.of("DOCUMENT_HOLDOUT", "FORM_HOLDOUT");
            case "CROSS_TITLE" -> List.of("DOCUMENT_HOLDOUT", "FORM_HOLDOUT", "TITLE_HOLDOUT");
            default -> throw new IllegalArgumentException(scope);
        };
        Evaluation primary = recipe.metrics.get(requiredMetrics.get(requiredMetrics.size() - 1));
        long positives = recipe.global.positives;
        long documents = recipe.observations.stream().filter(row -> row.positive)
                .map(row -> row.document.documentId).distinct().count();
        long forms = recipe.observations.stream().filter(row -> row.positive)
                .map(row -> row.document.form).distinct().count();
        long titles = recipe.observations.stream().filter(row -> row.positive)
                .map(row -> row.document.title).distinct().count();
        long independentLineages = recipe.observations.stream().filter(row -> row.positive)
                .filter(row -> row.document.lineage != null)
                .collect(java.util.stream.Collectors.groupingBy(row -> row.document.lineage,
                        java.util.stream.Collectors.mapping(row -> row.document.documentId,
                                java.util.stream.Collectors.toSet())))
                .values().stream().filter(ids -> ids.size() >= 2).count();
        boolean baseSupport = positives >= AUTO_POSITIVES && documents >= AUTO_DOCUMENTS;
        boolean scopeSupport = switch (scope) {
            case "WITHIN_LINEAGE" -> independentLineages >= 2;
            case "WITHIN_TITLE", "WITHIN_FAMILY" -> forms >= AUTO_FORMS;
            case "CROSS_TITLE" -> forms >= AUTO_FORMS && titles >= 2;
            default -> false;
        };
        boolean reviewScopeSupport = switch (scope) {
            case "WITHIN_LINEAGE" -> independentLineages >= 1;
            case "WITHIN_TITLE", "WITHIN_FAMILY" -> forms >= 2;
            case "CROSS_TITLE" -> titles >= 2;
            default -> false;
        };
        boolean globalQuality = value(recipe.global.precision) >= AUTO_PRECISION
                && recipe.global.recall >= AUTO_RECALL && recipe.global.f1 >= AUTO_F1;
        boolean holdoutQuality = requiredMetrics.stream().allMatch(name -> {
            Evaluation row = recipe.metrics.get(name);
            return row.predicted > 0 && value(row.precision) >= AUTO_PRECISION
                    && row.recall >= AUTO_RECALL && row.f1 >= AUTO_F1
                    && row.coverage >= AUTO_COVERAGE;
        });
        boolean stableControl = !"CONTROL_PARAMETER".equals(recipe.recipeType) || recipe.controlStable;
        boolean automatic = recipe.catalogPresent && baseSupport && scopeSupport && globalQuality
                && holdoutQuality && recipe.parameterCompleteRate >= 1.0 && stableControl;
        boolean review = reviewScopeSupport && primary.predicted > 0
                && value(primary.precision) >= REVIEW_PRECISION && documents >= 2
                && recipe.parameterCompleteRate >= 0.95;
        boolean poor = reviewScopeSupport && recipe.global.eligible >= 10 && positives >= 5
                && (value(recipe.global.precision) < REVIEW_PRECISION
                    || recipe.parameterCompleteRate < 0.95
                    || (primary.predicted >= 5 && value(primary.precision) < REVIEW_PRECISION));
        String classification = automatic ? "TRANSFER_ELIGIBLE"
                : review ? "REVIEW_ONLY"
                : poor ? "NOT_STRUCTURALLY_TRANSFERABLE"
                : "INSUFFICIENT_EVIDENCE";

        Decision decision = new Decision();
        decision.recipe = recipe;
        decision.recipeType = recipe.recipeType;
        decision.recipeKey = recipe.recipeKey;
        decision.ruleId = recipe.ruleId;
        decision.ruleName = recipe.ruleName;
        decision.transferScope = scope;
        decision.eligibilityClass = classification;
        decision.truePositive = primary.truePositive;
        decision.falsePositive = primary.falsePositive;
        decision.predicted = primary.predicted;
        decision.precision = primary.precision;
        decision.recall = primary.recall;
        decision.f1 = primary.f1;
        decision.coverage = primary.coverage;
        decision.automaticGatePass = automatic;
        decision.confidence = confidence(recipe, primary, classification);
        decision.rationale = rationale(recipe, scope, classification, positives, documents, forms,
                titles, independentLineages, baseSupport, scopeSupport, globalQuality,
                holdoutQuality, stableControl, ruleWideClass);
        Map<String, Object> gate = new LinkedHashMap<>();
        gate.put("scope", scope);
        gate.put("recipeType", recipe.recipeType);
        gate.put("recipeKey", recipe.recipeKey);
        gate.put("requiredHoldouts", requiredMetrics);
        gate.put("global", recipe.global.toMap());
        Map<String, Object> metrics = new LinkedHashMap<>();
        for (String name : requiredMetrics) metrics.put(name, recipe.metrics.get(name).toMap());
        gate.put("holdouts", metrics);
        gate.put("support", Map.of("positives", positives, "documents", documents,
                "forms", forms, "titles", titles, "independentLineages", independentLineages));
        gate.put("parameterCompleteness", recipe.parameterCompleteRate);
        gate.put("controlSignatureStable", stableControl);
        gate.put("catalogPresent", recipe.catalogPresent);
        gate.put("ruleWideClassification", ruleWideClass);
        gate.put("automaticGate", Map.of(
                "catalogPresent", recipe.catalogPresent,
                "baseSupport", baseSupport,
                "scopeSupport", scopeSupport,
                "globalQuality", globalQuality,
                "requiredHoldoutsPass", holdoutQuality,
                "completeParameters", recipe.parameterCompleteRate >= 1.0,
                "stableControl", stableControl,
                "passed", automatic));
        decision.gateEvidenceJson = MAPPER.writeValueAsString(gate);
        return decision;
    }

    private static String rationale(
            Recipe recipe, String scope, String classification, long positives, long documents,
            long forms, long titles, long independentLineages, boolean baseSupport,
            boolean scopeSupport, boolean globalQuality, boolean holdoutQuality,
            boolean stableControl, String ruleWideClass) {
        if (!recipe.catalogPresent) return "Recipe is historically observed, but the rule is absent "
                + "from the authoritative catalog snapshot; catalog reconciliation is required.";
        String evidence = "support=" + positives + ", documents=" + documents + ", forms=" + forms
                + ", titles=" + titles + ", independentLineages=" + independentLineages
                + ", parameters=" + format(recipe.parameterCompleteRate)
                + ", ruleWide=" + ruleWideClass;
        return switch (classification) {
            case "TRANSFER_ELIGIBLE" -> "This exact " + recipe.recipeType + " recipe passes " + scope
                    + " support, precision, holdout, parameter, catalog, and control gates ("
                    + evidence + "). Eligibility applies only to this recipe key.";
            case "REVIEW_ONLY" -> "This exact recipe provides a high-precision review signal but "
                    + "misses one or more automatic gates: baseSupport=" + baseSupport
                    + ", scopeSupport=" + scopeSupport + ", globalQuality=" + globalQuality
                    + ", holdouts=" + holdoutQuality + ", stableControl=" + stableControl
                    + " (" + evidence + ").";
            case "NOT_STRUCTURALLY_TRANSFERABLE" -> "This recipe has adequate observations, but "
                    + "its precision or parameter completeness is below the review boundary ("
                    + evidence + ").";
            default -> "This recipe lacks independent support or held-out predictions for " + scope
                    + " (" + evidence + ").";
        };
    }

    private static double confidence(Recipe recipe, Evaluation primary, String classification) {
        if (primary.predicted == 0) return 0.0;
        double score = 0.25 * value(recipe.global.precision) + 0.15 * recipe.global.recall
                + 0.25 * value(primary.precision) + 0.15 * primary.recall
                + 0.10 * primary.coverage + 0.10 * recipe.parameterCompleteRate;
        if ("INSUFFICIENT_EVIDENCE".equals(classification)) score *= 0.5;
        return Math.max(0.0, Math.min(1.0, score));
    }

    private static double parameterCompleteRate(
            Set<Long> instancePks, Map<Long, InstanceInfo> instances) {
        if (instancePks.isEmpty()) return 0.0;
        long complete = 0;
        for (Long instancePk : instancePks) {
            InstanceInfo instance = instances.get(instancePk);
            require(instance != null, "Unknown recipe rule instance " + instancePk);
            if (instance.complete) complete++;
        }
        return (double) complete / instancePks.size();
    }

    private static void clear(Connection connection, String buildId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM ref_rule_recipe_scope_eligibility WHERE build_id=?")) {
            statement.setString(1, buildId);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM ref_rule_recipe WHERE build_id=?")) {
            statement.setString(1, buildId);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                DELETE FROM ref_build_validation WHERE build_id=? AND validation_name LIKE 'recipe_%'""")) {
            statement.setString(1, buildId);
            statement.executeUpdate();
        }
    }

    private static void insert(Connection connection, String buildId, AnalysisResult result)
            throws Exception {
        try (PreparedStatement recipeStatement = connection.prepareStatement("""
                INSERT INTO ref_rule_recipe
                (build_id,rule_id,recipe_type,recipe_key,source_shape_id,source_anchor_id,
                 parameter_role,control_signature,parameter_template_signature,support_count,
                 eligible_count,distinct_document_count,distinct_form_count,distinct_title_count,
                 parameter_complete_rate,global_precision,global_recall,global_f1,global_coverage,
                 evidence_json)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", Statement.RETURN_GENERATED_KEYS);
             PreparedStatement scopeStatement = connection.prepareStatement("""
                INSERT INTO ref_rule_recipe_scope_eligibility
                (build_id,recipe_pk,transfer_scope,eligibility_class,confidence,
                 true_positive_count,false_positive_count,predicted_count,precision_value,
                 recall_value,f1_value,coverage_value,automatic_gate_pass,rationale,gate_evidence_json)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""")) {
            Map<Recipe, List<Decision>> byRecipe = new LinkedHashMap<>();
            for (Decision decision : result.decisions) {
                byRecipe.computeIfAbsent(decision.recipe, ignored -> new ArrayList<>()).add(decision);
            }
            for (Recipe recipe : result.recipes) {
                List<Observation> positives = recipe.observations.stream().filter(row -> row.positive).toList();
                recipeStatement.setString(1, buildId);
                recipeStatement.setString(2, recipe.ruleId);
                recipeStatement.setString(3, recipe.recipeType);
                recipeStatement.setString(4, recipe.recipeKey);
                setString(recipeStatement, 5, recipe.sourceShapeId);
                setString(recipeStatement, 6, recipe.sourceAnchorId);
                setString(recipeStatement, 7, recipe.parameterRole);
                setString(recipeStatement, 8, recipe.controlSignature);
                setString(recipeStatement, 9, recipe.parameterTemplateSignature);
                recipeStatement.setLong(10, recipe.global.positives);
                recipeStatement.setLong(11, recipe.global.eligible);
                recipeStatement.setLong(12, positives.stream().map(row -> row.document.documentId).distinct().count());
                recipeStatement.setLong(13, positives.stream().map(row -> row.document.form).distinct().count());
                recipeStatement.setLong(14, positives.stream().map(row -> row.document.title).distinct().count());
                recipeStatement.setDouble(15, recipe.parameterCompleteRate);
                setDouble(recipeStatement, 16, recipe.global.precision);
                recipeStatement.setDouble(17, recipe.global.recall);
                recipeStatement.setDouble(18, recipe.global.f1);
                recipeStatement.setDouble(19, recipe.global.coverage);
                recipeStatement.setString(20, recipeEvidence(recipe));
                recipeStatement.executeUpdate();
                try (ResultSet keys = recipeStatement.getGeneratedKeys()) {
                    require(keys.next(), "Recipe insert did not return a key");
                    recipe.recipePk = keys.getLong(1);
                }
                for (Decision row : byRecipe.getOrDefault(recipe, List.of())) {
                    scopeStatement.setString(1, buildId);
                    scopeStatement.setLong(2, recipe.recipePk);
                    scopeStatement.setString(3, row.transferScope);
                    scopeStatement.setString(4, row.eligibilityClass);
                    scopeStatement.setDouble(5, row.confidence);
                    scopeStatement.setLong(6, row.truePositive);
                    scopeStatement.setLong(7, row.falsePositive);
                    scopeStatement.setLong(8, row.predicted);
                    setDouble(scopeStatement, 9, row.precision);
                    scopeStatement.setDouble(10, row.recall);
                    scopeStatement.setDouble(11, row.f1);
                    scopeStatement.setDouble(12, row.coverage);
                    scopeStatement.setInt(13, row.automaticGatePass ? 1 : 0);
                    scopeStatement.setString(14, row.rationale);
                    scopeStatement.setString(15, row.gateEvidenceJson);
                    scopeStatement.addBatch();
                }
                scopeStatement.executeBatch();
            }
        }
    }

    private static String recipeEvidence(Recipe recipe) throws Exception {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("ruleName", recipe.ruleName);
        evidence.put("recipeType", recipe.recipeType);
        evidence.put("recipeKey", recipe.recipeKey);
        evidence.put("sourceShapeId", recipe.sourceShapeId);
        evidence.put("sourceAnchorId", recipe.sourceAnchorId);
        evidence.put("parameterRole", recipe.parameterRole);
        evidence.put("controlSignature", recipe.controlSignature);
        evidence.put("controlStable", recipe.controlStable);
        evidence.put("parameterTemplateSignature", recipe.parameterTemplateSignature);
        evidence.put("ruleInstancePks", recipe.instancePks);
        evidence.put("global", recipe.global.toMap());
        Map<String, Object> holdouts = new LinkedHashMap<>();
        for (Map.Entry<String, Evaluation> entry : recipe.metrics.entrySet()) {
            holdouts.put(entry.getKey(), entry.getValue().toMap());
        }
        evidence.put("holdouts", holdouts);
        return MAPPER.writeValueAsString(evidence);
    }

    private static void validate(Connection connection, AnalysisResult result) throws Exception {
        String buildId = result.buildId;
        addEqual(result, "recipe_total_census", result.recipes.size(), scalar(connection,
                "SELECT COUNT(*) FROM ref_rule_recipe WHERE build_id=?", buildId));
        addEqual(result, "recipe_scope_cartesian_census", result.recipes.size() * SCOPES.size(),
                scalar(connection, "SELECT COUNT(*) FROM ref_rule_recipe_scope_eligibility WHERE build_id=?", buildId));
        addEqual(result, "recipe_missing_scope_rows", 0, scalar(connection, """
                WITH scopes(value) AS (VALUES ('WITHIN_LINEAGE'),('WITHIN_TITLE'),('WITHIN_FAMILY'),('CROSS_TITLE'))
                SELECT COUNT(*) FROM ref_rule_recipe r CROSS JOIN scopes s
                LEFT JOIN ref_rule_recipe_scope_eligibility e ON e.build_id=r.build_id
                  AND e.recipe_pk=r.recipe_pk AND e.transfer_scope=s.value
                WHERE r.build_id=? AND e.recipe_scope_pk IS NULL""", buildId));
        for (String type : List.of("TABLE_SHAPE", "CELL_PARAMETER", "CONTROL_PARAMETER",
                "COMPLETE_PARAMETER_SET")) {
            require(scalar(connection, "SELECT COUNT(*) FROM ref_rule_recipe WHERE build_id=? AND recipe_type='"
                    + type + "'", buildId) > 0, "No recipes generated for " + type);
            result.validations.add(new Validation("recipe_type_" + type.toLowerCase(Locale.ROOT), 1, 1));
        }
        addEqual(result, "recipe_metric_bounds", 0, scalar(connection, """
                SELECT COUNT(*) FROM ref_rule_recipe_scope_eligibility WHERE build_id=? AND (
                  confidence<0 OR confidence>1 OR
                  (precision_value IS NOT NULL AND (precision_value<0 OR precision_value>1)) OR
                  recall_value<0 OR recall_value>1 OR f1_value<0 OR f1_value>1 OR
                  coverage_value<0 OR coverage_value>1)""", buildId));
        addEqual(result, "recipe_automatic_gate_recheck", 0,
                result.decisions.stream().filter(row -> "TRANSFER_ELIGIBLE".equals(row.eligibilityClass)
                        && !row.automaticGatePass).count());
        addEqual(result, "recipe_missing_catalog_not_automatic", 0, scalar(connection, """
                SELECT COUNT(*) FROM ref_rule_recipe_scope_eligibility e
                JOIN ref_rule_recipe r ON r.build_id=e.build_id AND r.recipe_pk=e.recipe_pk
                LEFT JOIN ref_rule_catalog_snapshot c ON c.build_id=r.build_id AND c.rule_id=r.rule_id
                WHERE e.build_id=? AND e.eligibility_class='TRANSFER_ELIGIBLE' AND c.rule_id IS NULL""", buildId));
        long lineageEdges = scalar(connection, """
                SELECT COUNT(*) FROM ref_document_lineage_edge
                WHERE build_id=? AND resolution_status='CONFIRMED'""", buildId);
        if (lineageEdges == 0) {
            addEqual(result, "recipe_no_lineage_evidence_means_insufficient", 0, scalar(connection, """
                    SELECT COUNT(*) FROM ref_rule_recipe_scope_eligibility
                    WHERE build_id=? AND transfer_scope='WITHIN_LINEAGE'
                      AND eligibility_class<>'INSUFFICIENT_EVIDENCE'""", buildId));
        }
        addEqual(result, "recipe_foreign_key_check", 0, foreignKeyViolations(connection));
        addEqual(result, "recipe_build_remains_staging_inactive", 1, scalar(connection, """
                SELECT COUNT(*) FROM ref_build WHERE build_id=? AND status='STAGING' AND active_flag=0""", buildId));

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_build_validation
                (build_id,validation_name,status,expected_count,actual_count,detail_text)
                VALUES (?,?, 'PASSED', ?, ?, ?)
                ON CONFLICT(build_id,validation_name) DO UPDATE SET
                  status=excluded.status,expected_count=excluded.expected_count,
                  actual_count=excluded.actual_count,detail_text=excluded.detail_text,
                  validated_at=CURRENT_TIMESTAMP""")) {
            for (Validation validation : result.validations) {
                statement.setString(1, buildId);
                statement.setString(2, validation.name);
                statement.setLong(3, validation.expected);
                statement.setLong(4, validation.actual);
                statement.setString(5, "Step 11.8C recipe-level eligibility gate");
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static String renderReport(Manifest manifest, AnalysisResult result) {
        StringBuilder report = new StringBuilder();
        report.append("# Step 11.8C recipe-level transfer eligibility\n\n")
                .append("- **Build:** `").append(manifest.buildId).append("`\n")
                .append("- **Status:** `").append(manifest.status).append("`\n")
                .append("- **Completed:** `").append(manifest.completedAt).append("`\n")
                .append("- **Database SHA-256:** `").append(manifest.databaseSha256).append("`\n")
                .append("- **Build state:** `STAGING`, inactive\n\n")
                .append("## Recipe census\n\n")
                .append("| Recipe type | Recipes |\n|---|---:|\n");
        for (String type : List.of("TABLE_SHAPE", "CELL_PARAMETER", "CONTROL_PARAMETER",
                "COMPLETE_PARAMETER_SET")) {
            report.append("| ").append(type).append(" | ")
                    .append(result.recipes.stream().filter(row -> type.equals(row.recipeType)).count())
                    .append(" |\n");
        }
        report.append("\n## Scope decisions\n\n")
                .append("| Scope | Transfer | Review | Insufficient | Not transferable |\n")
                .append("|---|---:|---:|---:|---:|\n");
        for (String scope : SCOPES) {
            Map<String, Long> counts = result.classCounts.getOrDefault(scope, Map.of());
            report.append("| ").append(scope).append(" | ")
                    .append(counts.getOrDefault("TRANSFER_ELIGIBLE", 0L)).append(" | ")
                    .append(counts.getOrDefault("REVIEW_ONLY", 0L)).append(" | ")
                    .append(counts.getOrDefault("INSUFFICIENT_EVIDENCE", 0L)).append(" | ")
                    .append(counts.getOrDefault("NOT_STRUCTURALLY_TRANSFERABLE", 0L)).append(" |\n");
        }
        report.append("\n## Strongest eligible recipes\n\n")
                .append("| Rule | Type | Scope | Support | Precision | Recall | F1 | Coverage |\n")
                .append("|---|---|---|---:|---:|---:|---:|---:|\n");
        result.decisions.stream().filter(row -> "TRANSFER_ELIGIBLE".equals(row.eligibilityClass))
                .sorted(Comparator.comparingLong((Decision row) -> row.recipe.global.positives).reversed())
                .limit(30).forEach(row -> report.append("| ").append(escape(row.recipe.ruleName))
                        .append(" | ").append(row.recipe.recipeType).append(" | ")
                        .append(row.transferScope).append(" | ").append(row.recipe.global.positives)
                        .append(" | ").append(format(value(row.precision)))
                        .append(" | ").append(format(row.recall)).append(" | ")
                        .append(format(row.f1)).append(" | ").append(format(row.coverage)).append(" |\n"));
        report.append("\nEligibility applies only to the exact stored recipe key. A runtime transfer must ")
                .append("also assemble every required parameter role from compatible eligible recipes; ")
                .append("a table-only or single-parameter recipe does not by itself authorize a complete rule instance.\n\n")
                .append("Validation gates passed: **").append(manifest.validationsPassed).append("**.\n");
        return report.toString();
    }

    private static String classSummary(AnalysisResult result, String scope) {
        Map<String, Long> counts = result.classCounts.getOrDefault(scope, Map.of());
        return "TRANSFER=" + counts.getOrDefault("TRANSFER_ELIGIBLE", 0L)
                + ", REVIEW=" + counts.getOrDefault("REVIEW_ONLY", 0L)
                + ", INSUFFICIENT=" + counts.getOrDefault("INSUFFICIENT_EVIDENCE", 0L)
                + ", NOT_TRANSFERABLE=" + counts.getOrDefault("NOT_STRUCTURALLY_TRANSFERABLE", 0L);
    }

    private static String ruleWideKey(String ruleId, String recipeType, String scope) {
        String method = switch (recipeType) {
            case "TABLE_SHAPE" -> "TABLE_SHAPE";
            case "CELL_PARAMETER" -> "CELL_PARAMETER";
            case "CONTROL_PARAMETER" -> "CONTROL_PARAMETER";
            case "COMPLETE_PARAMETER_SET" -> "COMPLETE_PARAMETER_SET";
            default -> throw new IllegalArgumentException(recipeType);
        };
        return ruleId + "|" + method + "|" + scope;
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

    private static Set<String> stringSet(JsonNode node, String field) {
        Set<String> result = new LinkedHashSet<>();
        JsonNode array = node.path(field);
        if (array.isArray()) for (JsonNode value : array) result.add(value.asText());
        return result;
    }

    private static Set<Long> longSet(JsonNode node, String field) {
        Set<Long> result = new LinkedHashSet<>();
        JsonNode array = node.path(field);
        if (array.isArray()) for (JsonNode value : array) result.add(value.asLong());
        return result;
    }

    private static Long nullableLong(ResultSet rows, int index) throws SQLException {
        long value = rows.getLong(index);
        return rows.wasNull() ? null : value;
    }

    private static String first(String... values) {
        for (String value : values) if (value != null && !value.isBlank()) return value;
        return null;
    }

    private static double value(Double value) { return value == null ? 0.0 : value; }
    private static String nullToEmpty(String value) { return value == null ? "" : value; }
    private static String format(double value) { return String.format(Locale.ROOT, "%.3f", value); }
    private static String escape(String value) { return value == null ? "" : value.replace("|", "\\|"); }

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

    private static void addEqual(AnalysisResult result, String name, long expected, long actual) {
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

    private static String sha256Text(String value) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder result = new StringBuilder(64);
        for (byte b : bytes) result.append(String.format("%02x", b));
        return result.toString();
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) if (read > 0) digest.update(buffer, 0, read);
        }
        StringBuilder result = new StringBuilder(64);
        for (byte b : digest.digest()) result.append(String.format("%02x", b));
        return result.toString();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private record Observation(String key, DocumentInfo document, boolean positive) {}
    private record Validation(String name, long expected, long actual) {}

    private static final class Counts {
        int positive;
        int eligible;
        void add(boolean positive) { eligible++; if (positive) this.positive++; }
    }

    private static final class DocumentInfo {
        long documentId;
        String title;
        String form;
        String family;
        String lineage;
    }

    private static final class Occurrence {
        String key;
        String shapeId;
        DocumentInfo document;
    }

    private static final class InstanceInfo {
        long instancePk;
        String ruleId;
        String ruleName;
        DocumentInfo document;
        boolean complete = true;
        List<Long> parameterPks = new ArrayList<>();
        List<String> descriptors = new ArrayList<>();
        String template;
    }

    private static final class Recipe {
        long recipePk;
        String recipeType;
        String recipeKey;
        String ruleId;
        String ruleName;
        String sourceShapeId;
        String sourceAnchorId;
        String parameterRole;
        String controlSignature;
        boolean controlStable = true;
        String parameterTemplateSignature;
        Set<Long> instancePks = new LinkedHashSet<>();
        List<Observation> observations = new ArrayList<>();
        Evaluation global;
        Map<String, Evaluation> metrics = new LinkedHashMap<>();
        double parameterCompleteRate;
        boolean catalogPresent;

        Recipe copyIdentity() {
            Recipe value = new Recipe();
            value.ruleId = ruleId;
            value.ruleName = ruleName;
            value.sourceShapeId = sourceShapeId;
            value.sourceAnchorId = sourceAnchorId;
            value.parameterRole = parameterRole;
            value.instancePks.addAll(instancePks);
            return value;
        }
    }

    public static final class Decision {
        public String recipeType;
        public String recipeKey;
        public String ruleId;
        public String ruleName;
        public String transferScope;
        public String eligibilityClass;
        public double confidence;
        public long truePositive;
        public long falsePositive;
        public long predicted;
        public Double precision;
        public double recall;
        public double f1;
        public double coverage;
        public boolean automaticGatePass;
        public String rationale;
        public String gateEvidenceJson;
        private Recipe recipe;
    }

    private static final class Evaluation {
        long positives;
        long eligible;
        long truePositive;
        long falsePositive;
        long predicted;
        long abstainedPositive;
        long abstainedNegative;
        Double precision;
        double recall;
        double f1;
        double coverage;

        static Evaluation base(long positives, long eligible) {
            Evaluation value = new Evaluation();
            value.positives = positives;
            value.eligible = eligible;
            return value;
        }

        Evaluation finish() {
            precision = predicted == 0 ? null : (double) truePositive / predicted;
            recall = positives == 0 ? 0.0 : (double) truePositive / positives;
            f1 = precision == null || precision + recall == 0 ? 0.0
                    : 2.0 * precision * recall / (precision + recall);
            coverage = eligible == 0 ? 0.0 : (double) predicted / eligible;
            return this;
        }

        Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("positives", positives);
            result.put("eligible", eligible);
            result.put("truePositive", truePositive);
            result.put("falsePositive", falsePositive);
            result.put("predicted", predicted);
            result.put("abstainedPositive", abstainedPositive);
            result.put("abstainedNegative", abstainedNegative);
            result.put("precision", precision);
            result.put("recall", recall);
            result.put("f1", f1);
            result.put("coverage", coverage);
            return result;
        }
    }

    private static final class AnalysisResult {
        String buildId;
        String startedAt;
        List<Recipe> recipes = new ArrayList<>();
        List<Decision> decisions = new ArrayList<>();
        Map<String, Map<String, Long>> classCounts = new LinkedHashMap<>();
        List<Validation> validations = new ArrayList<>();
    }

    public static final class Manifest {
        public String buildId;
        public String startedAt;
        public String completedAt;
        public String status;
        public String databasePath;
        public String databaseSha256;
        public long recipes;
        public long scopedDecisions;
        public Map<String, Long> recipeTypeCounts;
        public Map<String, Map<String, Long>> scopeClassCounts;
        public long validationsPassed;

        static Manifest from(AnalysisResult result) {
            Manifest row = new Manifest();
            row.buildId = result.buildId;
            row.startedAt = result.startedAt;
            row.recipes = result.recipes.size();
            row.scopedDecisions = result.decisions.size();
            row.recipeTypeCounts = new LinkedHashMap<>();
            for (Recipe recipe : result.recipes) row.recipeTypeCounts.merge(recipe.recipeType, 1L, Long::sum);
            row.scopeClassCounts = result.classCounts;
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
