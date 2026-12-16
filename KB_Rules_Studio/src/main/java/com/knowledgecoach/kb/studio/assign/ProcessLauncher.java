package com.knowledgecoach.kb.studio.assign;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Purpose: starts a tool as a separate Java process, copies its output lines to the log and stops it on cancel.
 * Place: the real ToolLauncher; the command is a list of arguments, so no value can be read as shell syntax.
 * Contract: stdout and stderr are merged; JVM and logger noise lines are dropped; the environment is passed unchanged.
 * Verification: ProcessLauncherTest.
 */
public final class ProcessLauncher implements ToolLauncher {

    /** The JVM that runs the Studio, so the tools use the same Java. */
    public static String javaExecutable() {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        return (Files.isRegularFile(bin.resolve("java.exe")) ? bin.resolve("java.exe") : bin.resolve("java")).toString();
    }

    @Override
    public int run(List<String> command, Path workDir, Consumer<String> log, BooleanSupplier cancelled) throws Exception {
        Files.createDirectories(workDir);
        ProcessBuilder builder = new ProcessBuilder(command).directory(workDir.toFile()).redirectErrorStream(true);
        Process process = builder.start();
        Thread pump = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) if (!noise(line)) log.accept(line);
            } catch (IOException ignored) {
                // The process ended or was killed; whatever was read is already logged.
            }
        }, "studio-tool-output");
        pump.setDaemon(true);
        pump.start();
        try {
            while (!process.waitFor(300, TimeUnit.MILLISECONDS)) {
                if (cancelled.getAsBoolean()) {
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                    pump.join(2_000);
                    throw new Cancelled();
                }
            }
            pump.join(5_000);
            return process.exitValue();
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    static boolean noise(String line) {
        return line.isBlank() || line.startsWith("SLF4J") || line.startsWith("WARNING:");
    }
}
