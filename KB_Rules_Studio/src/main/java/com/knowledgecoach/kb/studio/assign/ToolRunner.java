package com.knowledgecoach.kb.studio.assign;

import com.knowledgecoach.kb.studio.jobs.JobRunner;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Purpose: runs a tool inside a job: builds the java command, logs its output, turns a stop into a cancelled job.
 * Place: used by TitleService and AssignService; the launcher is the only thing a test replaces.
 * Contract: the command is java, the tool's jar, then plain arguments; a non-zero exit code is returned, not thrown.
 * Verification: AssignFlowTest.
 */
public final class ToolRunner {

    private final ToolLauncher launcher;

    public ToolRunner(ToolLauncher launcher) {
        this.launcher = launcher;
    }

    /** java --enable-native-access=ALL-UNNAMED -jar jar args...; the first flag only silences a JDK warning. */
    public static List<String> command(Path jar, String... args) {
        return command(jar, List.of(args));
    }

    /** java -cp jar MainClass args...: for a class of the jar that its manifest does not start. */
    public static List<String> classCommand(Path jar, String mainClass, List<String> args) {
        List<String> command = new ArrayList<>();
        command.add(ProcessLauncher.javaExecutable());
        command.add("--enable-native-access=ALL-UNNAMED");
        command.add("-cp");
        command.add(jar.toString());
        command.add(mainClass);
        command.addAll(args);
        return command;
    }

    public static List<String> command(Path jar, List<String> args) {
        List<String> command = new ArrayList<>();
        command.add(ProcessLauncher.javaExecutable());
        command.add("--enable-native-access=ALL-UNNAMED");
        command.add("-jar");
        command.add(jar.toString());
        command.addAll(args);
        return command;
    }

    public int run(JobRunner.JobContext context, Path workDir, List<String> command) throws Exception {
        return run(context, workDir, command, context::log);
    }

    /** Like run, with the output lines going to the given consumer (which can also log them). */
    public int run(JobRunner.JobContext context, Path workDir, List<String> command, java.util.function.Consumer<String> lines) throws Exception {
        try {
            return launcher.run(command, workDir, lines, context::cancelled);
        } catch (ToolLauncher.Cancelled cancelled) {
            throw new JobRunner.JobCancelledException();
        }
    }
}
