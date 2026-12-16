package com.knowledgecoach.kb.shapes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Purpose: command line entry of the shapes creator: one command per stage, plus chain and all.
 * Place: prepare copies an input build; init-db applies the migrations; import to bundles are the stages in order.
 * Contract: chain is import through bundles; all is prepare, then chain; import and scope need the shared rule catalog.
 * Verification: MainTest, StageChainSmokeTest.
 */
public final class Main {

    private static final List<String> CHAIN = List.of(
            "import", "lineage", "routing", "templates", "invariance", "scope", "recipes", "bundles");
    private static final List<String> STAGES = List.of(
            "init-db", "import", "lineage", "routing", "templates", "invariance", "scope", "recipes",
            "bundles", "verify", "validate", "publish-check");

    private Main() {}

    public static void main(String[] args) {
        System.exit(run(args));
    }

    static int run(String[] args) {
        try {
            Options options = Options.parse(args);
            if (options.help) {
                usage();
                return 0;
            }
            if (options.command == null) throw new IllegalArgumentException("A command is required");
            Workspace workspace = Workspace.resolve(options);
            if (options.command.equals("all") || options.command.equals("chain")) workspace.ruleCatalog(options);

            switch (options.command) {
                case "prepare" -> prepare(options, workspace);
                case "chain" -> runChain(options, workspace, workspace.buildOf(options));
                case "all" -> {
                    Path prepared = prepare(options, workspace);
                    runChain(options, workspace, prepared.getFileName().toString());
                }
                default -> {
                    if (!STAGES.contains(options.command)) {
                        throw new IllegalArgumentException("Unknown command: " + options.command);
                    }
                    runStage(options.command, options, workspace,
                            options.command.equals("init-db") ? null : workspace.buildOf(options));
                }
            }
            return 0;
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            usage();
            return 2;
        } catch (Exception e) {
            System.err.println(e.getClass().getSimpleName() + ": " + e.getMessage());
            return 1;
        }
    }

    private static Path prepare(Options options, Workspace workspace) throws Exception {
        if (options.buildDir == null) throw new IllegalArgumentException("--build-dir is required");
        System.out.println("== prepare");
        Path prepared = PrepareBuild.prepare(options.buildDir, workspace.workRoot);
        System.out.println("  work build: " + prepared);
        return prepared;
    }

    private static void runChain(Options options, Workspace workspace, String build) throws Exception {
        for (String stage : CHAIN) runStage(stage, options, workspace, build);
    }

    private static void runStage(String stage, Options options, Workspace workspace, String build)
            throws Exception {
        System.out.println("== " + stage);
        long started = System.nanoTime();
        String db = workspace.database.toString();
        switch (stage) {
            case "init-db" -> {
                try (InheritanceDatabase database = InheritanceDatabase.open(workspace.database)) {
                    System.out.println("  schema version " + database.currentSchemaVersion());
                }
            }
            case "import" -> {
                Path catalog = workspace.ruleCatalog(options);
                System.out.println("  catalog: " + describe(catalog));
                ReferenceCorpusImporter.main(new String[] {
                        "--manifest", workspace.workBuild(build).resolve("source_manifest.json").toString(),
                        "--db", db,
                        "--catalog", catalog.toString()});
            }
            case "lineage" -> {
                if (options.lineageManifest == null) {
                    System.out.println("  skipped (no --lineage-manifest)");
                } else {
                    Path effective = rewriteLineageBuild(options.lineageManifest, workspace.workBuild(build), build);
                    ReferenceLineageManifestImporter.main(new String[] {
                            "--db", db, "--build", build, "--manifest", effective.toString()});
                }
            }
            case "routing" -> ReferenceRoutingBuilder.main(withLegacy(options, new String[] {
                    "--db", db, "--build", build,
                    "--routing-config", workspace.configFile("routing.json").toString()}));
            case "templates" -> ReferenceTemplateBuilder.main(withLegacy(options, new String[] {
                    "--db", db, "--build", build}));
            case "invariance" -> ReferenceInvarianceAnalyzer.main(new String[] {"--db", db, "--build", build});
            case "scope" -> {
                Path catalog = workspace.ruleCatalog(options);
                System.out.println("  catalog: " + describe(catalog));
                ReferenceEligibilityScopeRefiner.main(new String[] {
                        "--db", db, "--build", build,
                        "--main-catalog", catalog.toString(),
                        "--expanded-catalog", catalog.toString(),
                        "--dependency-inventory",
                        workspace.configFile("catalogs/rule-metadata-dependency-inventory-3.json").toString()});
            }
            case "recipes" -> ReferenceRecipeEligibilityAnalyzer.main(new String[] {"--db", db, "--build", build});
            case "bundles" -> ReferenceTransferBundleAnalyzer.main(new String[] {"--db", db, "--build", build});
            case "verify" -> {
                if (options.rebuildDb == null) throw new IllegalArgumentException("--rebuild-db is required");
                ReferenceBuildReproducibilityVerifier.main(new String[] {
                        "--db", db, "--rebuild-db", options.rebuildDb.toString(), "--build", build});
            }
            case "validate" -> ReferenceBuildValidator.main(new String[] {"--db", db, "--build", build});
            case "publish-check" -> {
                if (options.approval == null) throw new IllegalArgumentException("--approval is required");
                ReferenceBuildPublisher.main(new String[] {
                        "--db", db, "--build", build, "--approval", options.approval.toString()});
            }
            default -> throw new IllegalArgumentException("Unknown stage: " + stage);
        }
        System.out.printf("  done in %.1f s%n", (System.nanoTime() - started) / 1e9);
    }

    /** Path, rule count and short SHA-256, so a job log shows which catalog a build was made from. */
    private static String describe(Path catalog) throws Exception {
        int rules = new ObjectMapper().readTree(catalog.toFile()).path("rules").size();
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(catalog));
        return catalog + " (" + rules + " rules, sha256 " + java.util.HexFormat.of().formatHex(digest).substring(0, 12) + ")";
    }

    private static String[] withLegacy(Options options, String[] args) {
        if (options.legacyMasterShapes == null) return args;
        List<String> all = new ArrayList<>(List.of(args));
        all.add("--legacy-master-shapes");
        all.add(options.legacyMasterShapes.toString());
        return all.toArray(String[]::new);
    }

    /** The lineage manifest is keyed by form identity; only its build ID guard follows the work build. */
    private static Path rewriteLineageBuild(Path manifest, Path workBuild, String build) throws Exception {
        ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        ObjectNode root = (ObjectNode) mapper.readTree(manifest.toFile());
        root.put("buildId", build);
        Path effective = workBuild.resolve("lineage_manifest.json");
        mapper.writeValue(effective.toFile(), root);
        return effective;
    }

    private static void usage() {
        System.out.println("Usage: kb-master-shapes-creator <command> [options]");
        System.out.println("  Commands: prepare, init-db, import, lineage, routing, templates, invariance,");
        System.out.println("            scope, recipes, bundles, verify, validate, publish-check, chain, all");
        System.out.println("  --root <dir>              module folder holding KB_Config (default: current folder or its parent)");
        System.out.println("  --catalog <file>          the rule catalog, Rule_Catalog.json, for import and scope (default:");
        System.out.println("                            ../KB_Rules_Assigner/KB_Config/catalogs/Rule_Catalog.json beside the root)");
        System.out.println("  --work <dir>              work folder (default: <root>/KB_Work)");
        System.out.println("  --db <file>               database (default: <work>/kc_reference.db)");
        System.out.println("  --build-dir <dir>         input build folder, .../staging/<buildId> (prepare, all)");
        System.out.println("  --build <id>              build ID (default: the only build in <work>/staging)");
        System.out.println("  --lineage-manifest <file> optional reviewed lineage decisions (lineage; skipped when absent)");
        System.out.println("  --legacy-master-shapes <dir>  optional legacy MASTER_SHAPES folder for count comparison");
        System.out.println("  --rebuild-db <file>       second database for verify");
        System.out.println("  --approval <file>         approval file for publish-check");
        System.out.println("  --help");
    }

    private static final class Options {
        String command;
        Path root;
        Path catalog;
        Path work;
        Path db;
        Path buildDir;
        String build;
        Path lineageManifest;
        Path legacyMasterShapes;
        Path rebuildDb;
        Path approval;
        boolean help;

        static Options parse(String[] args) {
            Options options = new Options();
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--root" -> options.root = Path.of(value(args, ++i, "--root"));
                    case "--catalog" -> options.catalog = Path.of(value(args, ++i, "--catalog"));
                    case "--work" -> options.work = Path.of(value(args, ++i, "--work"));
                    case "--db" -> options.db = Path.of(value(args, ++i, "--db"));
                    case "--build-dir" -> options.buildDir = Path.of(value(args, ++i, "--build-dir"));
                    case "--build" -> {
                        options.build = value(args, ++i, "--build");
                        if (!options.build.matches("[A-Za-z0-9._-]+")) {
                            throw new IllegalArgumentException("Build ID may contain only letters, numbers, '.', '_' and '-'");
                        }
                    }
                    case "--lineage-manifest" -> options.lineageManifest = Path.of(value(args, ++i, "--lineage-manifest"));
                    case "--legacy-master-shapes" -> options.legacyMasterShapes = Path.of(value(args, ++i, "--legacy-master-shapes"));
                    case "--rebuild-db" -> options.rebuildDb = Path.of(value(args, ++i, "--rebuild-db"));
                    case "--approval" -> options.approval = Path.of(value(args, ++i, "--approval"));
                    case "--help", "-h" -> options.help = true;
                    default -> {
                        if (args[i].startsWith("--") || options.command != null) {
                            throw new IllegalArgumentException("Unknown argument: " + args[i]);
                        }
                        options.command = args[i];
                    }
                }
            }
            return options;
        }

        private static String value(String[] args, int index, String option) {
            if (index >= args.length) throw new IllegalArgumentException(option + " requires a value");
            return args[index];
        }
    }

    private record Workspace(Path root, Path workRoot, Path database) {

        static Workspace resolve(Options options) {
            Path root = options.root != null ? options.root.toAbsolutePath().normalize() : findRoot();
            Path work = options.work != null ? options.work.toAbsolutePath().normalize() : root.resolve("KB_Work");
            Path database = options.db != null ? options.db.toAbsolutePath().normalize() : work.resolve("kc_reference.db");
            return new Workspace(root, work, database);
        }

        private static Path findRoot() {
            Path cwd = Path.of("").toAbsolutePath();
            if (Files.isDirectory(cwd.resolve("KB_Config"))) return cwd;
            if (cwd.getParent() != null && Files.isDirectory(cwd.getParent().resolve("KB_Config"))) return cwd.getParent();
            throw new IllegalArgumentException("Cannot find KB_Config; pass --root <dir>");
        }

        Path configFile(String relative) {
            Path file = root.resolve("KB_Config").resolve(relative);
            if (!Files.isRegularFile(file)) throw new IllegalArgumentException("Missing config file: " + file);
            return file;
        }

        /** The one rule catalog of the system: --catalog, or the assigner's file beside this module. */
        Path ruleCatalog(Options options) {
            Path file = options.catalog != null ? options.catalog.toAbsolutePath().normalize()
                    : root.resolveSibling("KB_Rules_Assigner").resolve("KB_Config/catalogs/Rule_Catalog.json").normalize();
            if (!Files.isRegularFile(file)) {
                throw new IllegalArgumentException("Rule catalog not found: " + file + " (pass --catalog <file>)");
            }
            return file;
        }

        Path workBuild(String build) {
            return workRoot.resolve("staging").resolve(build);
        }

        String buildOf(Options options) throws Exception {
            if (options.build != null) return options.build;
            Path staging = workRoot.resolve("staging");
            if (!Files.isDirectory(staging)) throw new IllegalArgumentException("No work builds in " + staging);
            try (Stream<Path> children = Files.list(staging)) {
                List<String> builds = children.filter(Files::isDirectory)
                        .map(path -> path.getFileName().toString()).sorted().toList();
                if (builds.size() != 1) {
                    throw new IllegalArgumentException("Pass --build; work builds: " + builds);
                }
                return builds.get(0);
            }
        }
    }
}
