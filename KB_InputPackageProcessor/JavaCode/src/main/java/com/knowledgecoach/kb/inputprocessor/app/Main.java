package com.knowledgecoach.kb.inputprocessor.app;

import com.knowledgecoach.kb.inputprocessor.audit.CompletenessAuditor;
import com.knowledgecoach.kb.inputprocessor.build.BuildAssembler;
import com.knowledgecoach.kb.inputprocessor.canonical.RuleCatalogMatcher;
import com.knowledgecoach.kb.inputprocessor.common.Hashing;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Purpose: command line entry: process (steps 0 and 1), build (step 2 audit and staging) or all.
 * Place: process maps KB_InputPackages/&lt;name&gt;_input to KB_OutputResults/&lt;name&gt;_output; build merges them.
 * Contract: exits 1 when no *_input package is found; process and all need the shared rule catalog (exit 2 without it).
 * Verification: PipelineSmokeTest, MainCatalogTest.
 */
public final class Main {

    private Main() {}

    public static void main(String[] args) {
        // POI ships log4j-api without an implementation; keep its status message off the console.
        System.setProperty("log4j2.StatusLogger.level", "OFF");
        System.setProperty("org.apache.logging.log4j.simplelog.StatusLogger.level", "OFF");
        System.exit(run(args));
    }

    static int run(String[] args) {
        try {
            Options options = Options.parse(args);
            if (options.help) {
                usage();
                return 0;
            }
            Layout layout = new Layout(options.resolveRoot());
            List<Layout.PackageRef> packages = layout.discover(options.packages);
            if (packages.isEmpty()) {
                System.err.println("No *_input packages found under " + layout.inputRoot());
                return 1;
            }

            boolean ok = true;
            if (options.command.equals("process") || options.command.equals("all")) {
                Path catalog = options.resolveCatalog(layout.root());
                System.out.println("[catalog] " + catalog + " (" + new RuleCatalogMatcher(catalog.toFile()).getRules().size()
                        + " rules, sha256 " + Hashing.sha256(catalog).substring(0, 12) + ")");
                for (Layout.PackageRef pkg : packages) {
                    System.out.println("[process] " + pkg.name() + " (title " + pkg.title() + ")");
                    PackageProcessor.Result result = PackageProcessor.process(layout, pkg, catalog, options.force, options.verbose);
                    System.out.println("  " + result.status() + ": " + result.message());
                    if (result.status() == PackageProcessor.Status.FAILED) ok = false;
                }
            }
            if (ok && (options.command.equals("build") || options.command.equals("all"))) {
                String buildId = options.buildId != null ? options.buildId : defaultBuildId();
                System.out.println("[build] " + buildId);
                CompletenessAuditor.AuditManifest audit = BuildAssembler.assemble(layout, packages, buildId);
                System.out.println("  " + audit.status + ": " + audit.documentsAudited + " documents, "
                        + audit.actualGroundTruthRules + " rules, " + audit.parameters + " parameters, "
                        + audit.resolvedObjectReferences + " resolved / " + audit.unresolvedObjectReferences
                        + " unresolved references");
                System.out.println("  build folder: " + layout.buildRoot(buildId));
            }
            return ok ? 0 : 1;
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            usage();
            return 2;
        } catch (Exception e) {
            System.err.println(e.getClass().getSimpleName() + ": " + e.getMessage());
            return 1;
        }
    }

    private static String defaultBuildId() {
        return "kb-" + DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").format(ZonedDateTime.now(ZoneOffset.UTC));
    }

    private static void usage() {
        System.out.println("Usage: kb-input-package-processor <process|build|all> [options]");
        System.out.println("  --root <dir>       folder holding KB_InputPackages and KB_OutputResults");
        System.out.println("                     (default: current folder, or its parent)");
        System.out.println("  --catalog <file>   the rule catalog, Rule_Catalog.json, for process/all (default:");
        System.out.println("                     ../KB_Rules_Assigner/KB_Config/catalogs/Rule_Catalog.json beside the root)");
        System.out.println("  --package <name>   only this package (the folder name without _input); repeatable");
        System.out.println("  --build-id <id>    build folder name for 'build'/'all' (default kb-<UTC time>)");
        System.out.println("  --force            delete and redo existing package outputs");
        System.out.println("  --verbose          show the enricher's per-document console log");
        System.out.println("  --help");
    }

    private static final class Options {
        String command;
        Path root;
        Path catalog;
        final Set<String> packages = new LinkedHashSet<>();
        String buildId;
        boolean force;
        boolean verbose;
        boolean help;

        static Options parse(String[] args) {
            Options options = new Options();
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "process", "build", "all" -> options.command = args[i];
                    case "--root" -> options.root = Path.of(value(args, ++i, "--root"));
                    case "--catalog" -> options.catalog = Path.of(value(args, ++i, "--catalog"));
                    case "--package" -> options.packages.add(value(args, ++i, "--package"));
                    case "--build-id" -> {
                        options.buildId = value(args, ++i, "--build-id");
                        if (!options.buildId.matches("[A-Za-z0-9._-]+")) {
                            throw new IllegalArgumentException("Build ID may contain only letters, numbers, '.', '_' and '-'");
                        }
                    }
                    case "--force" -> options.force = true;
                    case "--verbose" -> options.verbose = true;
                    case "--help", "-h" -> options.help = true;
                    default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
                }
            }
            if (!options.help && options.command == null) {
                throw new IllegalArgumentException("A command (process, build or all) is required");
            }
            return options;
        }

        Path resolveRoot() {
            if (root != null) return root.toAbsolutePath().normalize();
            Path cwd = Path.of("").toAbsolutePath();
            if (Layout.isRoot(cwd)) return cwd;
            if (cwd.getParent() != null && Layout.isRoot(cwd.getParent())) return cwd.getParent();
            throw new IllegalArgumentException("Cannot find KB_InputPackages; pass --root <dir>");
        }

        /** The one rule catalog of the system: --catalog, or the assigner's file beside this module. */
        Path resolveCatalog(Path root) {
            Path file = catalog != null ? catalog.toAbsolutePath().normalize()
                    : root.resolveSibling("KB_Rules_Assigner").resolve("KB_Config/catalogs/Rule_Catalog.json").normalize();
            if (!Files.isRegularFile(file)) {
                throw new IllegalArgumentException("Rule catalog not found: " + file + " (pass --catalog <file>)");
            }
            return file;
        }

        private static String value(String[] args, int index, String option) {
            if (index >= args.length) throw new IllegalArgumentException(option + " requires a value");
            return args[index];
        }
    }
}
