package com.knowledgecoach.kb.shapes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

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
import java.util.stream.Collectors;

/** Step 11.8D: assemble separately eligible recipes into complete transfer bundles. */
public final class ReferenceTransferBundleAnalyzer {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final List<String> SCOPES = List.of(
            "WITHIN_LINEAGE", "WITHIN_TITLE", "WITHIN_FAMILY", "CROSS_TITLE");
    private static final int AUTO_SUPPORT = 10;
    private static final int AUTO_DOCUMENTS = 5;
    private static final int AUTO_FORMS = 3;

    private ReferenceTransferBundleAnalyzer() {}

    public static void main(String[] args) throws Exception {
        Config config = Config.parse(args);
        if (config.help) {
            System.out.println("Usage: ReferenceTransferBundleAnalyzer [--db <path>] [--build <id>]");
            return;
        }
        Path databasePath = config.database.toAbsolutePath().normalize();
        Analysis result;
        try (InheritanceDatabase database = InheritanceDatabase.open(databasePath)) {
            String buildId = config.buildId == null ? onlyBuildId(databasePath) : config.buildId;
            database.requireMutableBuild(buildId);
            result = database.inTransaction(connection -> analyze(connection, buildId));
            database.checkpointWal();
        }

        Path validationRoot = databasePath.getParent().resolve("staging")
                .resolve(result.buildId).resolve("validation");
        Files.createDirectories(validationRoot);
        Manifest manifest = Manifest.from(result);
        manifest.completedAt = Instant.now().toString();
        manifest.databasePath = databasePath.toString();
        manifest.databaseSha256 = sha256(databasePath);
        MAPPER.writeValue(validationRoot.resolve("reference_transfer_bundle_manifest.json").toFile(), manifest);
        MAPPER.writeValue(validationRoot.resolve("complete_transfer_eligible_bundles.json").toFile(),
                result.decisions.stream().filter(row -> row.automaticGatePass).toList());
        MAPPER.writeValue(validationRoot.resolve("review_only_transfer_bundles.json").toFile(),
                result.decisions.stream().filter(row -> "REVIEW_ONLY".equals(row.eligibilityClass)).toList());
        MAPPER.writeValue(validationRoot.resolve("incomplete_transfer_bundles.json").toFile(),
                result.decisions.stream().filter(row -> "INCOMPLETE_COMPONENTS".equals(row.eligibilityClass)
                        || "CONFLICTING_COMPONENTS".equals(row.eligibilityClass)).toList());
        Path report = validationRoot.resolve("reference_transfer_bundle_report.md");
        Files.writeString(report, renderReport(manifest, result), StandardCharsets.UTF_8);

        System.out.println("Transfer bundles BUNDLE_ELIGIBILITY_COMPLETE");
        System.out.println("  build:                 " + result.buildId);
        System.out.println("  bundles:               " + result.bundles.size());
        System.out.println("  components:            " + result.bundles.stream()
                .mapToLong(row -> row.components.size()).sum());
        System.out.println("  scoped decisions:      " + result.decisions.size());
        for (String scope : SCOPES) {
            System.out.println("  " + scope + ": " + classSummary(result, scope));
        }
        System.out.println("  validations:           " + result.validations.size() + " passed");
        System.out.println("  report:                " + report);
    }

    private static Analysis analyze(Connection connection, String buildId) throws Exception {
        require("STAGING".equals(buildStatus(connection, buildId)),
                "Bundle analysis requires a STAGING build");
        require(scalar(connection, """
                SELECT COUNT(*) FROM ref_build_validation
                WHERE build_id=? AND validation_name LIKE 'recipe_%' AND status='PASSED'""",
                buildId) == 13, "Step 11.8C recipe validations are incomplete");

        Analysis result = new Analysis();
        result.buildId = buildId;
        result.startedAt = Instant.now().toString();
        Map<Long, DocumentInfo> documents = loadDocuments(connection, buildId);
        loadLineages(connection, buildId, documents);
        Map<Long, InstanceInfo> instances = loadInstances(connection, buildId, documents);
        List<Recipe> recipes = loadRecipes(connection, buildId);
        loadScopeDecisions(connection, buildId, recipes);
        result.bundles.addAll(assemble(recipes, instances));
        result.bundles.sort(Comparator.comparing((Bundle row) -> row.ruleId)
                .thenComparing(row -> row.sourceShapeId).thenComparing(row -> row.bundleKey));

        for (Bundle bundle : result.bundles) {
            for (String scope : SCOPES) {
                BundleDecision decision = classify(bundle, scope, instances);
                result.decisions.add(decision);
                result.classCounts.computeIfAbsent(scope, ignored -> new TreeMap<>())
                        .merge(decision.eligibilityClass, 1L, Long::sum);
            }
        }

        clear(connection, buildId);
        insert(connection, result);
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
                    DocumentInfo value = new DocumentInfo();
                    value.documentId = rows.getLong(1);
                    value.title = rows.getString(2);
                    value.form = rows.getString(3);
                    value.family = rows.getString(4);
                    result.put(value.documentId, value);
                }
            }
        }
        return result;
    }

    private static void loadLineages(Connection connection, String buildId,
                                     Map<Long, DocumentInfo> documents) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT lineage_id,parent_document_id,child_document_id
                FROM ref_document_lineage_edge
                WHERE build_id=? AND resolution_status='CONFIRMED'""")) {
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

    private static void assignLineage(Map<Long, DocumentInfo> documents, long id, String lineage) {
        DocumentInfo document = documents.get(id);
        require(document != null, "Unknown lineage document " + id);
        require(document.lineage == null || document.lineage.equals(lineage),
                "Document belongs to multiple confirmed lineages: " + id);
        document.lineage = lineage;
    }

    private static Map<Long, InstanceInfo> loadInstances(Connection connection, String buildId,
                                                          Map<Long, DocumentInfo> documents)
            throws SQLException {
        Map<Long, InstanceInfo> result = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT rule_instance_pk,rule_id,document_id
                FROM ref_rule_instance WHERE build_id=? ORDER BY rule_instance_pk""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    InstanceInfo value = new InstanceInfo();
                    value.instancePk = rows.getLong(1);
                    value.ruleId = rows.getString(2);
                    value.document = documents.get(rows.getLong(3));
                    require(value.document != null, "Unknown rule-instance document " + rows.getLong(3));
                    result.put(value.instancePk, value);
                }
            }
        }
        return result;
    }

    private static List<Recipe> loadRecipes(Connection connection, String buildId) throws Exception {
        List<Recipe> result = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT recipe_pk,rule_id,recipe_type,recipe_key,source_shape_id,source_anchor_id,
                       parameter_role,control_signature,parameter_template_signature,evidence_json
                FROM ref_rule_recipe WHERE build_id=? ORDER BY recipe_pk""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    Recipe value = new Recipe();
                    value.recipePk = rows.getLong(1);
                    value.ruleId = rows.getString(2);
                    value.recipeType = rows.getString(3);
                    value.recipeKey = rows.getString(4);
                    value.sourceShapeId = rows.getString(5);
                    value.sourceAnchorId = rows.getString(6);
                    value.parameterRole = rows.getString(7);
                    value.controlSignature = rows.getString(8);
                    value.parameterTemplateSignature = rows.getString(9);
                    JsonNode evidence = MAPPER.readTree(rows.getString(10));
                    value.ruleName = first(evidence.path("ruleName").asText(null), "Unknown rule");
                    JsonNode instancePks = evidence.path("ruleInstancePks");
                    if (instancePks.isArray()) {
                        for (JsonNode instancePk : instancePks) value.instancePks.add(instancePk.asLong());
                    }
                    result.add(value);
                }
            }
        }
        return result;
    }

    private static void loadScopeDecisions(Connection connection, String buildId,
                                           List<Recipe> recipes) throws SQLException {
        Map<Long, Recipe> byPk = recipes.stream().collect(Collectors.toMap(
                row -> row.recipePk, row -> row));
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT recipe_pk,transfer_scope,eligibility_class,confidence,automatic_gate_pass
                FROM ref_rule_recipe_scope_eligibility WHERE build_id=?""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    Recipe recipe = byPk.get(rows.getLong(1));
                    require(recipe != null, "Unknown recipe scope row " + rows.getLong(1));
                    ComponentDecision decision = new ComponentDecision();
                    decision.eligibilityClass = rows.getString(3);
                    decision.confidence = rows.getDouble(4);
                    decision.automatic = rows.getInt(5) == 1;
                    recipe.scopeDecisions.put(rows.getString(2), decision);
                }
            }
        }
        for (Recipe recipe : recipes) {
            require(recipe.scopeDecisions.size() == SCOPES.size(),
                    "Recipe is missing scoped decisions " + recipe.recipePk);
        }
    }

    private static List<Bundle> assemble(List<Recipe> recipes,
                                         Map<Long, InstanceInfo> instances) throws Exception {
        Map<String, List<Recipe>> tablesByRule = recipes.stream()
                .filter(row -> "TABLE_SHAPE".equals(row.recipeType))
                .collect(Collectors.groupingBy(row -> row.ruleId));
        Map<String, List<Recipe>> parametersByRule = recipes.stream()
                .filter(row -> "COMPLETE_PARAMETER_SET".equals(row.recipeType))
                .collect(Collectors.groupingBy(row -> row.ruleId));
        Map<String, Map<Long, List<Recipe>>> placementIndex = new HashMap<>();
        for (Recipe recipe : recipes) {
            if (!"CELL_PARAMETER".equals(recipe.recipeType)
                    && !"CONTROL_PARAMETER".equals(recipe.recipeType)) continue;
            String key = recipe.ruleId + "|" + recipe.sourceShapeId;
            Map<Long, List<Recipe>> byInstance = placementIndex.computeIfAbsent(key,
                    ignored -> new HashMap<>());
            for (long instancePk : recipe.instancePks) {
                byInstance.computeIfAbsent(instancePk, ignored -> new ArrayList<>()).add(recipe);
            }
        }

        Map<String, Bundle> groups = new LinkedHashMap<>();
        for (Map.Entry<String, List<Recipe>> ruleEntry : tablesByRule.entrySet()) {
            for (Recipe table : ruleEntry.getValue()) {
                Map<Long, List<Recipe>> placements = placementIndex.getOrDefault(
                        table.ruleId + "|" + table.sourceShapeId, Map.of());
                for (Recipe parameterSet : parametersByRule.getOrDefault(table.ruleId, List.of())) {
                    Set<Long> cooccurring = intersection(table.instancePks, parameterSet.instancePks);
                    for (long instancePk : cooccurring) {
                        require(instances.containsKey(instancePk), "Unknown bundle instance " + instancePk);
                        List<Recipe> actual = new ArrayList<>(placements.getOrDefault(instancePk, List.of()));
                        actual.sort(Comparator.comparingLong(row -> row.recipePk));
                        String componentSignature = actual.stream()
                                .map(row -> Long.toString(row.recipePk)).collect(Collectors.joining(","));
                        String groupKey = table.recipePk + "|" + parameterSet.recipePk + "|" + componentSignature;
                        Bundle bundle = groups.computeIfAbsent(groupKey, ignored -> {
                            Bundle value = new Bundle();
                            value.ruleId = table.ruleId;
                            value.ruleName = table.ruleName;
                            value.sourceShapeId = table.sourceShapeId;
                            value.tableRecipe = table;
                            value.parameterRecipe = parameterSet;
                            value.components.add(table);
                            value.components.add(parameterSet);
                            value.components.addAll(actual);
                            value.bundleKey = "bundle|" + table.sourceShapeId + "|" + table.ruleId
                                    + "|" + sha256Text(groupKey).substring(0, 24);
                            value.mapping = evaluateMapping(parameterSet.parameterTemplateSignature, actual);
                            return value;
                        });
                        bundle.instancePks.add(instancePk);
                    }
                }
            }
        }
        for (Bundle bundle : groups.values()) {
            bundle.documents.addAll(bundle.instancePks.stream().map(instances::get)
                    .map(row -> row.document).collect(Collectors.toCollection(LinkedHashSet::new)));
        }
        return new ArrayList<>(groups.values());
    }

    private static Mapping evaluateMapping(String template, List<Recipe> placements) {
        Mapping result = new Mapping();
        if ("NO_PARAMETERS".equals(template)) return result;
        List<Descriptor> descriptors = new ArrayList<>();
        for (String raw : template.split(";", -1)) descriptors.add(Descriptor.parse(raw));
        result.requiredParameters = descriptors.size();
        Map<String, List<Descriptor>> descriptorsByRole = descriptors.stream()
                .collect(Collectors.groupingBy(row -> row.role, LinkedHashMap::new, Collectors.toList()));
        List<Recipe> cells = placements.stream().filter(row -> "CELL_PARAMETER".equals(row.recipeType)).toList();
        List<Recipe> controls = placements.stream().filter(row -> "CONTROL_PARAMETER".equals(row.recipeType)).toList();

        for (Map.Entry<String, List<Descriptor>> roleEntry : descriptorsByRole.entrySet()) {
            String role = roleEntry.getKey();
            List<Descriptor> required = roleEntry.getValue();
            long unsupported = required.stream().filter(row -> !"CELL".equals(row.granularity)).count();
            if (unsupported > 0) {
                required.stream().filter(row -> !"CELL".equals(row.granularity))
                        .forEach(row -> result.missing.add(row.raw + " [unsupported granularity]"));
            }
            long requiredCells = required.size() - unsupported;
            List<Recipe> matchingCells = cells.stream()
                    .filter(row -> role.equals(row.parameterRole)).toList();
            result.mappedParameters += Math.min(requiredCells, matchingCells.size());
            if (matchingCells.size() < requiredCells) {
                result.missing.add(role + " [missing " + (requiredCells - matchingCells.size()) + " cell mapping(s)]");
            } else if (matchingCells.size() > requiredCells) {
                result.conflicts.add(role + " [" + matchingCells.size() + " cells for "
                        + requiredCells + " parameter(s)]");
            }

            Map<String, Long> requiredControls = required.stream()
                    .filter(row -> "CELL".equals(row.granularity) && !row.inputType.isBlank())
                    .collect(Collectors.groupingBy(row -> row.inputType, LinkedHashMap::new, Collectors.counting()));
            for (Map.Entry<String, Long> controlEntry : requiredControls.entrySet()) {
                result.requiredControls += controlEntry.getValue();
                long matches = controls.stream().filter(row -> role.equals(row.parameterRole))
                        .filter(row -> controlMatches(controlEntry.getKey(), row.controlSignature)).count();
                result.mappedControls += Math.min(matches, controlEntry.getValue());
                if (matches < controlEntry.getValue()) {
                    result.missing.add(role + " [missing " + controlEntry.getKey() + " control]");
                } else if (matches > controlEntry.getValue()) {
                    result.conflicts.add(role + " [" + matches + " " + controlEntry.getKey()
                            + " controls for " + controlEntry.getValue() + " parameter(s)]");
                }
            }
        }
        return result;
    }

    private static boolean controlMatches(String inputType, String signature) {
        if (signature == null) return false;
        return signature.equalsIgnoreCase(inputType)
                || signature.toLowerCase(Locale.ROOT).startsWith(inputType.toLowerCase(Locale.ROOT) + ":");
    }

    private static BundleDecision classify(Bundle bundle, String scope,
                                           Map<Long, InstanceInfo> instances) throws Exception {
        List<ComponentDecision> components = bundle.components.stream()
                .map(row -> row.scopeDecisions.get(scope)).toList();
        boolean hasNotTransferable = components.stream().anyMatch(
                row -> "NOT_STRUCTURALLY_TRANSFERABLE".equals(row.eligibilityClass));
        boolean allAutomatic = components.stream().allMatch(row -> row.automatic
                && "TRANSFER_ELIGIBLE".equals(row.eligibilityClass));
        boolean allReviewOrBetter = components.stream().allMatch(row ->
                "TRANSFER_ELIGIBLE".equals(row.eligibilityClass)
                        || "REVIEW_ONLY".equals(row.eligibilityClass));

        int support = bundle.instancePks.size();
        long documents = bundle.documents.size();
        long forms = bundle.documents.stream().map(row -> row.form).distinct().count();
        long titles = bundle.documents.stream().map(row -> row.title).distinct().count();
        long lineages = bundle.documents.stream().filter(row -> row.lineage != null)
                .collect(Collectors.groupingBy(row -> row.lineage,
                        Collectors.mapping(row -> row.documentId, Collectors.toSet())))
                .values().stream().filter(ids -> ids.size() >= 2).count();
        boolean automaticSupport = support >= AUTO_SUPPORT && documents >= AUTO_DOCUMENTS
                && switch (scope) {
                    case "WITHIN_LINEAGE" -> lineages >= 2;
                    case "WITHIN_TITLE", "WITHIN_FAMILY" -> forms >= AUTO_FORMS;
                    case "CROSS_TITLE" -> forms >= AUTO_FORMS && titles >= 2;
                    default -> false;
                };
        boolean reviewSupport = documents >= 2 && switch (scope) {
            case "WITHIN_LINEAGE" -> lineages >= 1;
            case "WITHIN_TITLE", "WITHIN_FAMILY" -> forms >= 2;
            case "CROSS_TITLE" -> titles >= 2;
            default -> false;
        };
        boolean mappingComplete = bundle.mapping.complete();
        boolean conflict = !bundle.mapping.conflicts.isEmpty();
        boolean automatic = mappingComplete && !conflict && automaticSupport && allAutomatic;
        String classification;
        if (conflict) classification = "CONFLICTING_COMPONENTS";
        else if (!mappingComplete) classification = "INCOMPLETE_COMPONENTS";
        else if (hasNotTransferable) classification = "NOT_TRANSFERABLE";
        else if (automatic) classification = "COMPLETE_TRANSFER_ELIGIBLE";
        else if (reviewSupport && allReviewOrBetter) classification = "REVIEW_ONLY";
        else classification = "INCOMPLETE_COMPONENTS";

        BundleDecision result = new BundleDecision();
        result.bundle = bundle;
        result.bundleKey = bundle.bundleKey;
        result.ruleId = bundle.ruleId;
        result.ruleName = bundle.ruleName;
        result.sourceShapeId = bundle.sourceShapeId;
        result.transferScope = scope;
        result.eligibilityClass = classification;
        result.automaticGatePass = automatic;
        result.supportCount = support;
        result.distinctDocuments = documents;
        result.distinctForms = forms;
        result.distinctTitles = titles;
        result.missingComponents.addAll(bundle.mapping.missing);
        if (!automaticSupport) result.missingComponents.add("scope support gate not met");
        if (!allAutomatic && !allReviewOrBetter) result.missingComponents.add("one or more component recipes lack scoped eligibility");
        result.conflictingComponents.addAll(bundle.mapping.conflicts);
        double componentConfidence = components.stream().mapToDouble(row -> row.confidence).min().orElse(0);
        result.confidence = automatic ? componentConfidence
                : "REVIEW_ONLY".equals(classification) ? Math.min(0.89, componentConfidence) : 0;
        result.rationale = rationale(result, mappingComplete, automaticSupport, allAutomatic,
                allReviewOrBetter, hasNotTransferable);
        Map<String, Object> gate = new LinkedHashMap<>();
        gate.put("bundleKey", bundle.bundleKey);
        gate.put("scope", scope);
        gate.put("support", Map.of("instances", support, "documents", documents,
                "forms", forms, "titles", titles, "independentLineages", lineages));
        gate.put("mapping", bundle.mapping.toMap());
        gate.put("componentDecisions", bundle.components.stream().map(row -> Map.of(
                "recipePk", row.recipePk, "recipeType", row.recipeType,
                "recipeKey", row.recipeKey, "eligibilityClass",
                row.scopeDecisions.get(scope).eligibilityClass,
                "automatic", row.scopeDecisions.get(scope).automatic)).toList());
        gate.put("automaticGate", Map.of("mappingComplete", mappingComplete,
                "noConflicts", !conflict, "scopeSupport", automaticSupport,
                "allComponentsAutomatic", allAutomatic, "passed", automatic));
        result.gateEvidenceJson = MAPPER.writeValueAsString(gate);
        return result;
    }

    private static String rationale(BundleDecision row, boolean mappingComplete,
                                    boolean automaticSupport, boolean allAutomatic,
                                    boolean allReviewOrBetter, boolean hasNotTransferable) {
        return switch (row.eligibilityClass) {
            case "COMPLETE_TRANSFER_ELIGIBLE" -> "This exact bundle has a scoped-eligible table recipe, "
                    + "complete parameter template, every required cell/control mapping, no ambiguity, and "
                    + "adequate independent support. Eligibility applies only to this bundle key and scope.";
            case "REVIEW_ONLY" -> "The complete bundle is historically coherent and all components are review "
                    + "quality or better, but it does not satisfy every automatic gate.";
            case "CONFLICTING_COMPONENTS" -> "The historical bundle contains ambiguous cell or control choices: "
                    + String.join("; ", row.conflictingComponents) + ".";
            case "NOT_TRANSFERABLE" -> "At least one required component was classified as structurally "
                    + "not transferable for this scope (componentFailure=" + hasNotTransferable + ").";
            default -> "The bundle is incomplete for this scope (mappingComplete=" + mappingComplete
                    + ", automaticSupport=" + automaticSupport + ", allAutomatic=" + allAutomatic
                    + ", allReviewOrBetter=" + allReviewOrBetter + ").";
        };
    }

    private static void clear(Connection connection, String buildId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM ref_rule_transfer_bundle WHERE build_id=?")) {
            statement.setString(1, buildId);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                DELETE FROM ref_build_validation
                WHERE build_id=? AND validation_name LIKE 'bundle_%'""")) {
            statement.setString(1, buildId);
            statement.executeUpdate();
        }
    }

    private static void insert(Connection connection, Analysis result) throws Exception {
        try (PreparedStatement bundleStatement = connection.prepareStatement("""
                INSERT INTO ref_rule_transfer_bundle
                (build_id,rule_id,rule_name,source_shape_id,parameter_recipe_pk,bundle_key,
                 support_count,distinct_document_count,distinct_form_count,distinct_title_count,
                 required_parameter_count,mapped_parameter_count,required_control_count,
                 mapped_control_count,component_count,parameter_mapping_complete,conflict_count,evidence_json)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", Statement.RETURN_GENERATED_KEYS);
             PreparedStatement componentStatement = connection.prepareStatement("""
                INSERT INTO ref_rule_transfer_bundle_component
                (build_id,bundle_pk,recipe_pk,component_type,parameter_descriptor,
                 component_position,required_flag,evidence_json)
                VALUES (?,?,?,?,?,?,?,?)""");
             PreparedStatement scopeStatement = connection.prepareStatement("""
                INSERT INTO ref_rule_transfer_bundle_scope_eligibility
                (build_id,bundle_pk,transfer_scope,eligibility_class,confidence,automatic_gate_pass,
                 missing_components_json,conflicting_components_json,rationale,gate_evidence_json)
                VALUES (?,?,?,?,?,?,?,?,?,?)""")) {
            Map<Bundle, List<BundleDecision>> byBundle = result.decisions.stream()
                    .collect(Collectors.groupingBy(row -> row.bundle, LinkedHashMap::new, Collectors.toList()));
            for (Bundle bundle : result.bundles) {
                bundleStatement.setString(1, result.buildId);
                bundleStatement.setString(2, bundle.ruleId);
                bundleStatement.setString(3, bundle.ruleName);
                bundleStatement.setString(4, bundle.sourceShapeId);
                bundleStatement.setLong(5, bundle.parameterRecipe.recipePk);
                bundleStatement.setString(6, bundle.bundleKey);
                bundleStatement.setInt(7, bundle.instancePks.size());
                bundleStatement.setInt(8, bundle.documents.size());
                bundleStatement.setLong(9, bundle.documents.stream().map(row -> row.form).distinct().count());
                bundleStatement.setLong(10, bundle.documents.stream().map(row -> row.title).distinct().count());
                bundleStatement.setInt(11, bundle.mapping.requiredParameters);
                bundleStatement.setLong(12, bundle.mapping.mappedParameters);
                bundleStatement.setLong(13, bundle.mapping.requiredControls);
                bundleStatement.setLong(14, bundle.mapping.mappedControls);
                bundleStatement.setInt(15, bundle.components.size());
                bundleStatement.setInt(16, bundle.mapping.complete() ? 1 : 0);
                bundleStatement.setInt(17, bundle.mapping.conflicts.size());
                bundleStatement.setString(18, bundleEvidence(bundle));
                bundleStatement.executeUpdate();
                try (ResultSet keys = bundleStatement.getGeneratedKeys()) {
                    require(keys.next(), "Bundle insert did not return a key");
                    bundle.bundlePk = keys.getLong(1);
                }
                int position = 0;
                for (Recipe component : bundle.components) {
                    componentStatement.setString(1, result.buildId);
                    componentStatement.setLong(2, bundle.bundlePk);
                    componentStatement.setLong(3, component.recipePk);
                    componentStatement.setString(4, component.recipeType);
                    componentStatement.setString(5, component.parameterRole);
                    componentStatement.setInt(6, position++);
                    componentStatement.setInt(7, 1);
                    componentStatement.setString(8, MAPPER.writeValueAsString(Map.of(
                            "recipeKey", component.recipeKey,
                            "sourceAnchorId", nullToEmpty(component.sourceAnchorId),
                            "controlSignature", nullToEmpty(component.controlSignature))));
                    componentStatement.addBatch();
                }
                componentStatement.executeBatch();
                for (BundleDecision decision : byBundle.getOrDefault(bundle, List.of())) {
                    scopeStatement.setString(1, result.buildId);
                    scopeStatement.setLong(2, bundle.bundlePk);
                    scopeStatement.setString(3, decision.transferScope);
                    scopeStatement.setString(4, decision.eligibilityClass);
                    scopeStatement.setDouble(5, decision.confidence);
                    scopeStatement.setInt(6, decision.automaticGatePass ? 1 : 0);
                    scopeStatement.setString(7, MAPPER.writeValueAsString(decision.missingComponents));
                    scopeStatement.setString(8, MAPPER.writeValueAsString(decision.conflictingComponents));
                    scopeStatement.setString(9, decision.rationale);
                    scopeStatement.setString(10, decision.gateEvidenceJson);
                    scopeStatement.addBatch();
                }
                scopeStatement.executeBatch();
            }
        }
    }

    private static String bundleEvidence(Bundle bundle) throws Exception {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("bundleKey", bundle.bundleKey);
        evidence.put("ruleId", bundle.ruleId);
        evidence.put("ruleName", bundle.ruleName);
        evidence.put("sourceShapeId", bundle.sourceShapeId);
        evidence.put("parameterTemplateSignature", bundle.parameterRecipe.parameterTemplateSignature);
        evidence.put("ruleInstancePks", bundle.instancePks);
        evidence.put("componentRecipePks", bundle.components.stream().map(row -> row.recipePk).toList());
        evidence.put("mapping", bundle.mapping.toMap());
        return MAPPER.writeValueAsString(evidence);
    }

    private static void validate(Connection connection, Analysis result) throws Exception {
        String buildId = result.buildId;
        addEqual(result, "bundle_total_census", result.bundles.size(), scalar(connection,
                "SELECT COUNT(*) FROM ref_rule_transfer_bundle WHERE build_id=?", buildId));
        addEqual(result, "bundle_scope_cartesian_census", result.bundles.size() * SCOPES.size(),
                scalar(connection, "SELECT COUNT(*) FROM ref_rule_transfer_bundle_scope_eligibility WHERE build_id=?", buildId));
        addEqual(result, "bundle_component_census", result.bundles.stream().mapToLong(row -> row.components.size()).sum(),
                scalar(connection, "SELECT COUNT(*) FROM ref_rule_transfer_bundle_component WHERE build_id=?", buildId));
        addZero(result, "bundle_missing_table_component", scalar(connection, """
                SELECT COUNT(*) FROM ref_rule_transfer_bundle b
                WHERE b.build_id=? AND (SELECT COUNT(*) FROM ref_rule_transfer_bundle_component c
                  WHERE c.build_id=b.build_id AND c.bundle_pk=b.bundle_pk
                    AND c.component_type='TABLE_SHAPE') != 1""", buildId));
        addZero(result, "bundle_missing_parameter_set_component", scalar(connection, """
                SELECT COUNT(*) FROM ref_rule_transfer_bundle b
                WHERE b.build_id=? AND (SELECT COUNT(*) FROM ref_rule_transfer_bundle_component c
                  WHERE c.build_id=b.build_id AND c.bundle_pk=b.bundle_pk
                    AND c.component_type='COMPLETE_PARAMETER_SET') != 1""", buildId));
        addZero(result, "bundle_automatic_gate_recheck", scalar(connection, """
                SELECT COUNT(*) FROM ref_rule_transfer_bundle_scope_eligibility
                WHERE build_id=? AND ((eligibility_class='COMPLETE_TRANSFER_ELIGIBLE')
                  != (automatic_gate_pass=1))""", buildId));
        addZero(result, "bundle_automatic_mapping_complete", scalar(connection, """
                SELECT COUNT(*) FROM ref_rule_transfer_bundle_scope_eligibility e
                JOIN ref_rule_transfer_bundle b ON b.build_id=e.build_id AND b.bundle_pk=e.bundle_pk
                WHERE e.build_id=? AND e.automatic_gate_pass=1
                  AND (b.parameter_mapping_complete=0 OR b.conflict_count>0)""", buildId));
        addZero(result, "bundle_automatic_components_eligible", scalar(connection, """
                SELECT COUNT(*) FROM ref_rule_transfer_bundle_scope_eligibility e
                WHERE e.build_id=? AND e.automatic_gate_pass=1 AND EXISTS (
                  SELECT 1 FROM ref_rule_transfer_bundle_component bc
                  LEFT JOIN ref_rule_recipe_scope_eligibility re
                    ON re.build_id=bc.build_id AND re.recipe_pk=bc.recipe_pk
                   AND re.transfer_scope=e.transfer_scope
                  WHERE bc.build_id=e.build_id AND bc.bundle_pk=e.bundle_pk
                    AND (re.recipe_scope_pk IS NULL OR re.automatic_gate_pass=0
                         OR re.eligibility_class!='TRANSFER_ELIGIBLE'))""", buildId));
        addZero(result, "bundle_no_lineage_evidence_means_not_automatic", scalar(connection, """
                SELECT COUNT(*) FROM ref_rule_transfer_bundle_scope_eligibility e
                WHERE e.build_id=? AND e.transfer_scope='WITHIN_LINEAGE'
                  AND e.automatic_gate_pass=1
                  AND NOT EXISTS (SELECT 1 FROM ref_document_lineage_edge l
                    WHERE l.build_id=e.build_id AND l.resolution_status='CONFIRMED')""", buildId));
        addZero(result, "bundle_foreign_key_check", foreignKeyViolations(connection));
        addEqual(result, "bundle_build_remains_staging_inactive", 1, scalar(connection, """
                SELECT COUNT(*) FROM ref_build WHERE build_id=? AND status='STAGING' AND active_flag=0""", buildId));
        addZero(result, "bundle_empty_support", scalar(connection,
                "SELECT COUNT(*) FROM ref_rule_transfer_bundle WHERE build_id=? AND support_count=0", buildId));
        writeValidations(connection, result);
    }

    private static void addEqual(Analysis result, String name, long expected, long actual) {
        require(expected == actual, name + " expected=" + expected + " actual=" + actual);
        result.validations.add(new Validation(name, "PASSED", expected, actual,
                "expected=" + expected + "; actual=" + actual));
    }

    private static void addZero(Analysis result, String name, long actual) {
        addEqual(result, name, 0, actual);
    }

    private static void writeValidations(Connection connection, Analysis result) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_build_validation
                (build_id,validation_name,status,expected_count,actual_count,detail_text)
                VALUES (?,?,?,?,?,?)
                ON CONFLICT(build_id,validation_name) DO UPDATE SET
                  status=excluded.status,expected_count=excluded.expected_count,
                  actual_count=excluded.actual_count,detail_text=excluded.detail_text,
                  validated_at=CURRENT_TIMESTAMP""")) {
            for (Validation validation : result.validations) {
                statement.setString(1, result.buildId);
                statement.setString(2, validation.name);
                statement.setString(3, validation.status);
                statement.setLong(4, validation.expected);
                statement.setLong(5, validation.actual);
                statement.setString(6, validation.details);
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static long foreignKeyViolations(Connection connection) throws SQLException {
        long count = 0;
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("PRAGMA foreign_key_check")) {
            while (rows.next()) count++;
        }
        return count;
    }

    private static String renderReport(Manifest manifest, Analysis result) {
        StringBuilder report = new StringBuilder();
        report.append("# Step 11.8D complete transfer bundles\n\n")
                .append("- **Build:** `").append(manifest.buildId).append("`\n")
                .append("- **Status:** `BUNDLE_ELIGIBILITY_COMPLETE`\n")
                .append("- **Completed:** `").append(manifest.completedAt).append("`\n")
                .append("- **Database SHA-256:** `").append(manifest.databaseSha256).append("`\n")
                .append("- **Build state:** `STAGING`, inactive\n\n")
                .append("## Bundle census\n\n")
                .append("- Bundles: **").append(manifest.bundleCount).append("**\n")
                .append("- Components: **").append(manifest.componentCount).append("**\n")
                .append("- Scoped decisions: **").append(manifest.scopedDecisionCount).append("**\n\n")
                .append("## Scope decisions\n\n")
                .append("| Scope | Complete transfer | Review | Incomplete | Conflicting | Not transferable |\n")
                .append("|---|---:|---:|---:|---:|---:|\n");
        for (String scope : SCOPES) {
            Map<String, Long> counts = result.classCounts.getOrDefault(scope, Map.of());
            report.append("| ").append(scope).append(" | ")
                    .append(counts.getOrDefault("COMPLETE_TRANSFER_ELIGIBLE", 0L)).append(" | ")
                    .append(counts.getOrDefault("REVIEW_ONLY", 0L)).append(" | ")
                    .append(counts.getOrDefault("INCOMPLETE_COMPONENTS", 0L)).append(" | ")
                    .append(counts.getOrDefault("CONFLICTING_COMPONENTS", 0L)).append(" | ")
                    .append(counts.getOrDefault("NOT_TRANSFERABLE", 0L)).append(" |\n");
        }
        report.append("\n## Complete transfer-eligible bundles\n\n")
                .append("| Rule | Shape | Scope | Support | Documents | Forms | Components |\n")
                .append("|---|---|---|---:|---:|---:|---:|\n");
        result.decisions.stream().filter(row -> row.automaticGatePass)
                .sorted(Comparator.comparingInt((BundleDecision row) -> row.supportCount).reversed())
                .forEach(row -> report.append("| ").append(escape(row.ruleName)).append(" | `")
                        .append(row.sourceShapeId).append("` | ").append(row.transferScope).append(" | ")
                        .append(row.supportCount).append(" | ").append(row.distinctDocuments).append(" | ")
                        .append(row.distinctForms).append(" | ").append(row.bundle.components.size()).append(" |\n"));
        report.append("\nA complete-transfer decision applies only to the exact bundle key and scope. ")
                .append("It does not authorize a structurally different placement or a target mapping that ")
                .append("fails runtime alignment.\n\nValidation gates passed: **")
                .append(manifest.validationsPassed).append("**.\n");
        return report.toString();
    }

    private static String classSummary(Analysis result, String scope) {
        Map<String, Long> counts = result.classCounts.getOrDefault(scope, Map.of());
        return "COMPLETE=" + counts.getOrDefault("COMPLETE_TRANSFER_ELIGIBLE", 0L)
                + ", REVIEW=" + counts.getOrDefault("REVIEW_ONLY", 0L)
                + ", INCOMPLETE=" + counts.getOrDefault("INCOMPLETE_COMPONENTS", 0L)
                + ", CONFLICTING=" + counts.getOrDefault("CONFLICTING_COMPONENTS", 0L)
                + ", NOT_TRANSFERABLE=" + counts.getOrDefault("NOT_TRANSFERABLE", 0L);
    }

    private static Set<Long> intersection(Set<Long> first, Set<Long> second) {
        Set<Long> result = new LinkedHashSet<>(first);
        result.retainAll(second);
        return result;
    }

    private static long scalar(Connection connection, String sql, String buildId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                require(rows.next(), "Scalar query returned no rows");
                return rows.getLong(1);
            }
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

    private static String onlyBuildId(Path databasePath) throws Exception {
        try (Connection connection = java.sql.DriverManager.getConnection(
                "jdbc:sqlite:file:" + databasePath.toString().replace('\\', '/') + "?mode=ro");
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT build_id FROM ref_build ORDER BY created_at")) {
            require(rows.next(), "Database has no reference build");
            String result = rows.getString(1);
            require(!rows.next(), "Database contains multiple builds; specify --build");
            return result;
        }
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(path)) {
            byte[] buffer = new byte[1024 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) digest.update(buffer, 0, read);
        }
        StringBuilder result = new StringBuilder();
        for (byte value : digest.digest()) result.append(String.format("%02x", value));
        return result.toString();
    }

    private static String sha256Text(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            StringBuilder result = new StringBuilder();
            for (byte item : digest.digest(value.getBytes(StandardCharsets.UTF_8))) {
                result.append(String.format("%02x", item));
            }
            return result.toString();
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private static String first(String... values) {
        for (String value : values) if (value != null && !value.isBlank()) return value;
        return null;
    }

    private static String nullToEmpty(String value) { return value == null ? "" : value; }

    private static String escape(String value) {
        return nullToEmpty(value).replace("|", "\\|").replace("\n", " ");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private static final class DocumentInfo {
        long documentId;
        String title;
        String form;
        String family;
        String lineage;

        @Override public boolean equals(Object other) {
            return other instanceof DocumentInfo row && row.documentId == documentId;
        }
        @Override public int hashCode() { return Long.hashCode(documentId); }
    }

    private static final class InstanceInfo {
        long instancePk;
        String ruleId;
        DocumentInfo document;
    }

    private static final class ComponentDecision {
        String eligibilityClass;
        double confidence;
        boolean automatic;
    }

    private static final class Recipe {
        long recipePk;
        String ruleId;
        String ruleName;
        String recipeType;
        String recipeKey;
        String sourceShapeId;
        String sourceAnchorId;
        String parameterRole;
        String controlSignature;
        String parameterTemplateSignature;
        Set<Long> instancePks = new LinkedHashSet<>();
        Map<String, ComponentDecision> scopeDecisions = new LinkedHashMap<>();
    }

    private static final class Descriptor {
        String raw;
        String role;
        String granularity;
        String inputType;

        static Descriptor parse(String raw) {
            String[] parts = raw.split("\\|", -1);
            require(parts.length == 3, "Invalid parameter descriptor " + raw);
            Descriptor result = new Descriptor();
            result.raw = raw;
            result.role = parts[0];
            result.granularity = parts[1];
            result.inputType = parts[2];
            return result;
        }
    }

    private static final class Mapping {
        int requiredParameters;
        long mappedParameters;
        long requiredControls;
        long mappedControls;
        List<String> missing = new ArrayList<>();
        List<String> conflicts = new ArrayList<>();

        boolean complete() {
            return mappedParameters == requiredParameters && mappedControls == requiredControls
                    && missing.isEmpty();
        }

        Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("requiredParameters", requiredParameters);
            result.put("mappedParameters", mappedParameters);
            result.put("requiredControls", requiredControls);
            result.put("mappedControls", mappedControls);
            result.put("complete", complete());
            result.put("missing", missing);
            result.put("conflicts", conflicts);
            return result;
        }
    }

    private static final class Bundle {
        long bundlePk;
        String bundleKey;
        String ruleId;
        String ruleName;
        String sourceShapeId;
        Recipe tableRecipe;
        Recipe parameterRecipe;
        List<Recipe> components = new ArrayList<>();
        Set<Long> instancePks = new LinkedHashSet<>();
        Set<DocumentInfo> documents = new LinkedHashSet<>();
        Mapping mapping;
    }

    public static final class BundleDecision {
        private Bundle bundle;
        public String bundleKey;
        public String ruleId;
        public String ruleName;
        public String sourceShapeId;
        public String transferScope;
        public String eligibilityClass;
        public boolean automaticGatePass;
        public double confidence;
        public int supportCount;
        public long distinctDocuments;
        public long distinctForms;
        public long distinctTitles;
        public List<String> missingComponents = new ArrayList<>();
        public List<String> conflictingComponents = new ArrayList<>();
        public String rationale;
        public String gateEvidenceJson;
    }

    private static final class Analysis {
        String buildId;
        String startedAt;
        List<Bundle> bundles = new ArrayList<>();
        List<BundleDecision> decisions = new ArrayList<>();
        Map<String, Map<String, Long>> classCounts = new LinkedHashMap<>();
        List<Validation> validations = new ArrayList<>();
    }

    private record Validation(String name, String status, long expected, long actual, String details) {}

    public static final class Manifest {
        public String buildId;
        public String status = "BUNDLE_ELIGIBILITY_COMPLETE";
        public String startedAt;
        public String completedAt;
        public String databasePath;
        public String databaseSha256;
        public long bundleCount;
        public long componentCount;
        public long scopedDecisionCount;
        public Map<String, Map<String, Long>> scopeClassCounts;
        public long validationsPassed;

        static Manifest from(Analysis result) {
            Manifest value = new Manifest();
            value.buildId = result.buildId;
            value.startedAt = result.startedAt;
            value.bundleCount = result.bundles.size();
            value.componentCount = result.bundles.stream().mapToLong(row -> row.components.size()).sum();
            value.scopedDecisionCount = result.decisions.size();
            value.scopeClassCounts = result.classCounts;
            value.validationsPassed = result.validations.size();
            return value;
        }
    }

    private static final class Config {
        Path database;
        String buildId;
        boolean help;

        static Config parse(String[] args) {
            Config result = new Config();
            for (int index = 0; index < args.length; index++) {
                switch (args[index]) {
                    case "--db" -> result.database = Path.of(args[++index]);
                    case "--build" -> result.buildId = args[++index];
                    case "--help", "-h" -> result.help = true;
                    default -> throw new IllegalArgumentException("Unknown argument: " + args[index]);
                }
            }
                        if (!result.help && result.database == null) throw new IllegalArgumentException("--db is required");
            return result;
        }
    }
}
