package com.knowledgecoach.kb.inputprocessor.app;

import com.knowledgecoach.kb.inputprocessor.audit.CompletenessAuditor;
import com.knowledgecoach.kb.inputprocessor.build.BuildAssembler;

import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Command line entry point.
 *
 * <pre>
 *   process  steps 0 and 1 for each package: KB_InputPackages/&lt;name&gt;_input -> KB_OutputResults/&lt;name&gt;_output
 *   build    combine the processed packages into KB_OutputResults/staging/&lt;buildId&gt; and run the audit (step 2)
 *   all      process, then build
 * </pre>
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
                for (Layout.PackageRef pkg : packages) {
                    System.out.println("[process] " + pkg.name() + " (title " + pkg.title() + ")");
                    PackageProcessor.Result result = PackageProcessor.process(layout, pkg, options.force, options.verbose);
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
        System.out.println("  --package <name>   only this package (the folder name without _input); repeatable");
        System.out.println("  --build-id <id>    build folder name for 'build'/'all' (default kb-<UTC time>)");
        System.out.println("  --force            delete and redo existing package outputs");
        System.out.println("  --verbose          show the enricher's per-document console log");
        System.out.println("  --help");
    }

    private static final class Options {
        String command;
        Path root;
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

        private static String value(String[] args, int index, String option) {
            if (index >= args.length) throw new IllegalArgumentException(option + " requires a value");
            return args[index];
        }
    }
}
