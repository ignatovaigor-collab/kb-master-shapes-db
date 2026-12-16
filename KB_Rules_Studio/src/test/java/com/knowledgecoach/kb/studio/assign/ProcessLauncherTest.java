package com.knowledgecoach.kb.studio.assign;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProcessLauncherTest {

    /** The child process: prints some lines and exits with the given code, or sleeps until it is killed. */
    public static final class Child {
        public static void main(String[] args) throws Exception {
            System.out.println("SLF4J: noise that is dropped");
            System.out.println("hello " + args[1]);
            System.err.println("WARNING: also dropped");
            System.err.println("from stderr");
            if (args[0].equals("sleep")) Thread.sleep(60_000);
            System.exit(Integer.parseInt(args[0]));
        }
    }

    private static List<String> child(String mode, String text) {
        return List.of(ProcessLauncher.javaExecutable(), "-cp", System.getProperty("java.class.path"), Child.class.getName(), mode, text);
    }

    @Test
    void anExitCodeAndTheOutputLinesComeBack(@TempDir Path dir) throws Exception {
        List<String> lines = new ArrayList<>();

        int exit = new ProcessLauncher().run(child("3", "world"), dir, lines::add, () -> false);

        assertEquals(3, exit);
        assertTrue(lines.contains("hello world"));
        assertTrue(lines.contains("from stderr"));
        assertFalse(lines.stream().anyMatch(l -> l.startsWith("SLF4J") || l.startsWith("WARNING:")));
    }

    @Test
    void aCancelStopsTheProcess(@TempDir Path dir) {
        AtomicBoolean cancel = new AtomicBoolean();
        new Thread(() -> {
            try {
                Thread.sleep(1_000);
            } catch (InterruptedException ignored) {
                // The test thread only needs the flag set.
            }
            cancel.set(true);
        }).start();

        long started = System.nanoTime();
        assertThrows(ToolLauncher.Cancelled.class, () -> new ProcessLauncher().run(child("sleep", "x"), dir, line -> { }, cancel::get));

        assertTrue((System.nanoTime() - started) / 1_000_000_000 < 30, "the sleeping child was killed, not waited for");
    }

    @Test
    void argumentsAreNeverReadAsShellSyntax(@TempDir Path dir) throws Exception {
        List<String> lines = new ArrayList<>();

        int exit = new ProcessLauncher().run(child("0", "a b & echo injected; $(x) 'q' %PATH%"), dir, lines::add, () -> false);

        assertEquals(0, exit);
        assertTrue(lines.contains("hello a b & echo injected; $(x) 'q' %PATH%"));
        assertFalse(lines.contains("injected"));
    }
}
