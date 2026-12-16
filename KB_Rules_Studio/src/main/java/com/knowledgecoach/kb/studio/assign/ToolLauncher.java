package com.knowledgecoach.kb.studio.assign;

import java.nio.file.Path;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Purpose: runs one command line tool of the pipeline (processor or assigner jar) and reports its exit code.
 * Place: the Studio's only link to the other modules; tests replace it with a fake that writes the expected files.
 * Contract: output lines go to the log consumer; when cancelled() turns true the tool is stopped and the call throws.
 * Verification: AssignFlowTest, ProcessLauncherTest.
 */
public interface ToolLauncher {

    /** Thrown by run() when the cancel check turned true and the tool was stopped. */
    final class Cancelled extends RuntimeException {
        public Cancelled() {
            super("Cancelled");
        }
    }

    /** The exit code of the tool; the command is the full argument list, with no shell involved. */
    int run(List<String> command, Path workDir, Consumer<String> log, BooleanSupplier cancelled) throws Exception;
}
