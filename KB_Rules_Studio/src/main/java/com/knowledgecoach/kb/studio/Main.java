package com.knowledgecoach.kb.studio;

import com.knowledgecoach.kb.studio.server.StudioServer;
import java.io.PrintStream;

/**
 * Purpose: starts the KC Rules Studio: a local web server with the browser UI, the JSON API and the job runner.
 * Place: the shaded jar's main class; run it from the KB_Rules_Studio folder, then open the printed address.
 * Contract: a bad setting exits with 1; --help prints the options; a started server runs until the process is stopped.
 * Verification: StudioConfigTest.
 */
public final class Main {

    private Main() {}

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && ("--help".equals(args[0]) || "help".equals(args[0]))) {
            usage(System.out);
            return;
        }
        StudioConfig config;
        try {
            config = StudioConfig.of(args, System.getenv());
        } catch (IllegalArgumentException e) {
            System.err.println("Error: " + e.getMessage());
            usage(System.err);
            System.exit(1);
            return;
        }
        StudioServer server = StudioServer.start(config, System.getenv());
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "studio-shutdown"));
        System.out.println("KC Rules Studio is running at http://127.0.0.1:" + server.port() + "/ (this computer only)");
        System.out.println("KB database: " + config.kbDb());
        System.out.println("Run database: " + config.runDb());
        System.out.println("Work folder: " + config.workDir());
        Thread.currentThread().join();
    }

    static void usage(PrintStream out) {
        out.println("""
                Usage: java -jar kb-rules-studio.jar [options]   (run it from the KB_Rules_Studio folder)
                  --port <n>             default 8095; 0 picks a free port                       (STUDIO_PORT)
                  --kb-db <file>         the KB reference database, opened read-only             (STUDIO_KB_DB)
                  --run-db <file>        the assigner's run database                             (STUDIO_RUN_DB)
                  --work-dir <dir>       uploads, job records and logs; default KB_Work          (STUDIO_WORK_DIR)
                  --azure-config <file>  Azure OpenAI settings file; never shown in the UI       (STUDIO_AZURE_CONFIG)
                  --workers <n>          background jobs at the same time, 1..8; default 2       (STUDIO_WORKERS)
                """);
    }
}
