package com.knowledgecoach.kb.studio;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/**
 * Purpose: the settings of one Studio run: port, databases, work folder, tool folders and the Azure config file.
 * Place: built by Main from the command line and STUDIO_* variables; the command line wins, then the variable.
 * Contract: paths are made absolute; the port is 0..65535 (0 picks a free one); no setting ever holds a secret.
 * Verification: StudioConfigTest.
 */
public record StudioConfig(int port, Path kbDb, Path runDb, Path workDir, Path azureConfig, int workers,
        Path assignerHome, Path processorHome, Path shapesHome) {

    public static final int DEFAULT_PORT = 8095;
    static final Set<String> OPTIONS = Set.of("--port", "--kb-db", "--run-db", "--work-dir", "--azure-config", "--workers",
            "--assigner-home", "--processor-home", "--shapes-home");

    public StudioConfig {
        if (port < 0 || port > 65_535) throw new IllegalArgumentException("port must be 0..65535, not " + port);
        if (workers < 1 || workers > 8) throw new IllegalArgumentException("workers must be 1..8, not " + workers);
        kbDb = kbDb.toAbsolutePath().normalize();
        runDb = runDb.toAbsolutePath().normalize();
        workDir = workDir.toAbsolutePath().normalize();
        azureConfig = azureConfig.toAbsolutePath().normalize();
        assignerHome = assignerHome.toAbsolutePath().normalize();
        processorHome = processorHome.toAbsolutePath().normalize();
        shapesHome = shapesHome.toAbsolutePath().normalize();
    }

    public Path assignerJar() {
        return assignerHome.resolve("KB_Rules_Assigner_App").resolve("target").resolve("kb-rules-assigner.jar");
    }

    public Path processorJar() {
        return processorHome.resolve("JavaCode").resolve("target").resolve("kb-input-package-processor.jar");
    }

    public Path shapesJar() {
        return shapesHome.resolve("JavaCode").resolve("target").resolve("kb-master-shapes-creator.jar");
    }

    /** The Studio's own Knowledge Base area: the processor root (packages, outputs, builds) and one folder per pipeline. */
    public Path kbRoot() {
        return workDir.resolve("kb");
    }

    /** The processor root of the Studio: KB_InputPackages, KB_OutputResults and the input builds. */
    public Path kbProcessorRoot() {
        return kbRoot().resolve("proc");
    }

    public Path pipelineDir(String pipelineId) {
        return kbRoot().resolve("pipelines").resolve(pipelineId);
    }

    /** The reference database a pipeline makes. */
    public Path pipelineDb(String pipelineId) {
        return pipelineDir(pipelineId).resolve("work").resolve("kc_reference.db");
    }

    public Path parentRankingConfig() {
        return assignerHome.resolve("KB_Config").resolve("parent_ranking.json");
    }

    public Path ruleMapping() {
        return assignerHome.resolve("KB_Config").resolve("rule_mapping.json");
    }

    public Path ruleFamilies() {
        return assignerHome.resolve("KB_Config").resolve("rule_families.json");
    }

    public Path ruleCatalog() {
        return assignerHome.resolve("KB_Config").resolve("catalogs").resolve("Rule_Catalog.json");
    }

    /** The PDFs of the header's Explain menu: the name in /docs/{name}.pdf and the file, each next to the module folders. */
    public static final Map<String, String> DOCS = Map.of("readme", "README.pdf", "bigpicture", "BigPicture.pdf");

    /** The PDF behind a name of the Explain menu, or null when the name is not on the list. */
    public Path docPdf(String name) {
        String file = DOCS.get(name);
        return file == null ? null : assignerHome.resolveSibling(file);
    }

    /** Defaults assume the working folder is KB_Rules_Studio next to KB_Master_Shapes_Creator and KB_Rules_Assigner. */
    public static StudioConfig of(String[] args, Map<String, String> env) {
        Map<String, String> given = new java.util.HashMap<>();
        for (int i = 0; i < args.length; i += 2) {
            if (!OPTIONS.contains(args[i])) throw new IllegalArgumentException("Unknown option " + args[i]);
            if (i + 1 >= args.length || args[i + 1].startsWith("--")) throw new IllegalArgumentException("Option " + args[i] + " needs a value");
            if (given.put(args[i], args[i + 1]) != null) throw new IllegalArgumentException("Option " + args[i] + " is given twice");
        }
        Path assignerHome = Path.of(text("--assigner-home", "STUDIO_ASSIGNER_HOME", "../KB_Rules_Assigner", given, env));
        return new StudioConfig(
                integer("--port", "STUDIO_PORT", DEFAULT_PORT, given, env),
                Path.of(text("--kb-db", "STUDIO_KB_DB", "../KB_Master_Shapes_Creator/KB_Work/kc_reference.db", given, env)),
                Path.of(text("--run-db", "STUDIO_RUN_DB", assignerHome.resolve("KB_Rules_Work/runs.db").toString(), given, env)),
                Path.of(text("--work-dir", "STUDIO_WORK_DIR", "KB_Work", given, env)),
                Path.of(text("--azure-config", "STUDIO_AZURE_CONFIG", assignerHome.resolve("KB_Config/AzureOpenAI.config").toString(), given, env)),
                integer("--workers", "STUDIO_WORKERS", 2, given, env),
                assignerHome,
                Path.of(text("--processor-home", "STUDIO_PROCESSOR_HOME", "../KB_InputPackageProcessor", given, env)),
                Path.of(text("--shapes-home", "STUDIO_SHAPES_HOME", "../KB_Master_Shapes_Creator", given, env)));
    }

    private static String text(String option, String variable, String fallback, Map<String, String> given, Map<String, String> env) {
        String value = given.get(option);
        if (value == null) value = env.get(variable);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static int integer(String option, String variable, int fallback, Map<String, String> given, Map<String, String> env) {
        String value = text(option, variable, Integer.toString(fallback), given, env);
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(option + " must be a number, not '" + value + "'");
        }
    }
}
