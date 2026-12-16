package com.knowledgecoach.kb.studio.jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JobRunnerTest {

    private StudioDatabase database;
    private JobStore store;
    private JobRunner runner;

    @BeforeEach
    void open(@TempDir Path dir) throws Exception {
        database = StudioDatabase.open(dir.resolve("studio.db"));
        store = new JobStore(database, new ObjectMapper());
        runner = new JobRunner(store, 1);
    }

    @AfterEach
    void close() {
        runner.close();
    }

    private String await(String id, String status) throws Exception {
        for (int i = 0; i < 200; i++) {
            String now = store.get(id).path("status").asText();
            if (now.equals(status)) return now;
            Thread.sleep(25);
        }
        throw new AssertionError("Job " + id + " is " + store.get(id).path("status").asText() + ", not " + status);
    }

    @Test
    void aFinishedJobKeepsItsProgressAndLog() throws Exception {
        String id = runner.submit("test", "Count", context -> {
            context.log("start");
            context.progress(1, 3, "one of three");
            context.log("end");
        });

        await(id, "DONE");
        JsonNode job = store.get(id);
        assertEquals("test", job.path("kind").asText());
        assertEquals(1, job.path("progressDone").asInt());
        assertEquals(3, job.path("progressTotal").asInt());
        assertEquals("one of three", job.path("message").asText());
        assertTrue(job.path("startedAt").asText().length() > 0 && job.path("finishedAt").asText().length() > 0);
        JsonNode lines = store.lines(id, 0, 10);
        assertEquals(2, lines.size());
        assertEquals("start", lines.get(0).path("line").asText());
        assertEquals(1, store.lines(id, 1, 10).size());
    }

    @Test
    void aFailingTaskEndsFailedWithItsMessage() throws Exception {
        String id = runner.submit("test", "Boom", context -> {
            throw new IllegalStateException("disk full");
        });

        await(id, "FAILED");
        assertTrue(store.get(id).path("message").asText().contains("disk full"));
        assertTrue(store.lines(id, 0, 10).get(0).path("line").asText().contains("Failed"));
    }

    @Test
    void aQueuedJobIsCancelledAtOnceAndNeverRuns() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        String first = runner.submit("test", "Blocker", context -> {
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        boolean[] ran = {false};
        boolean[] skipped = {false};
        String second = runner.submit("test", "Queued", context -> ran[0] = true, () -> skipped[0] = true);

        assertEquals("CANCELLED", runner.cancel(second));
        release.countDown();
        await(first, "DONE");
        Thread.sleep(150);

        assertEquals("CANCELLED", store.get(second).path("status").asText());
        assertFalse(ran[0]);
        assertTrue(skipped[0], "the owner of the job is told it never started, so it can free what it reserved");
    }

    @Test
    void aRunningTaskStopsWhenItChecksForCancel() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        String id = runner.submit("test", "Loop", context -> {
            started.countDown();
            while (true) {
                context.checkCancelled();
                Thread.sleep(10);
            }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));

        assertEquals("RUNNING", runner.cancel(id));

        await(id, "CANCELLED");
        assertTrue(store.get(id).path("cancelRequested").asBoolean());
    }

    @Test
    void jobsLeftOpenByAStopAreInterruptedAtTheNextStart() throws Exception {
        String queued = store.create("test", "left queued");
        String running = store.create("test", "left running");
        store.start(running);
        String done = store.create("test", "done");
        store.start(done);
        store.finish(done, "DONE", null);

        try (JobRunner second = new JobRunner(store, 1)) {
            assertEquals("INTERRUPTED", store.get(queued).path("status").asText());
            assertEquals("INTERRUPTED", store.get(running).path("status").asText());
            assertEquals("DONE", store.get(done).path("status").asText());
        }
    }

    @Test
    void aFinalStateIsNeverOverwritten() throws Exception {
        String id = store.create("test", "once");
        assertTrue(store.start(id));
        store.finish(id, "CANCELLED", "stopped");
        store.finish(id, "DONE", null);
        assertFalse(store.start(id));

        assertEquals("CANCELLED", store.get(id).path("status").asText());
    }

    @Test
    void aNewerSchemaVersionIsRefused(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("future.db");
        StudioDatabase.open(file);
        try (Connection c = StudioDatabase.open(file).connect(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO studio_schema_version(version, applied_at) VALUES (99, 'x')");
        }

        assertThrows(IllegalStateException.class, () -> StudioDatabase.open(file));
    }

    @Test
    void anUnknownJobIsNull() throws Exception {
        assertEquals(null, store.get("job-nope"));
        assertEquals(null, store.requestCancel("job-nope"));
    }
}
