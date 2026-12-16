package com.knowledgecoach.kb.studio.jobs;

import java.sql.SQLException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Purpose: runs long work (a processor build, a rule judgement) in the background and records state, progress and log.
 * Place: the Studio's only way to start slow work; the HTTP API submits a task and the UI polls the job record.
 * Contract: a task polls checkCancelled(); jobs open at startup become INTERRUPTED; nothing here retries a failed job.
 * Verification: JobRunnerTest.
 */
public final class JobRunner implements AutoCloseable {

    /** One unit of background work. */
    public interface JobTask {
        void run(JobContext context) throws Exception;
    }

    /** What a running task can do: write log lines, report progress and see a cancel request. */
    public interface JobContext {
        String jobId();

        void log(String line);

        void progress(int done, int total, String message);

        boolean cancelled();

        /** Throws JobCancelledException when cancel was requested, so the task unwinds and the job ends CANCELLED. */
        void checkCancelled();
    }

    public static final class JobCancelledException extends RuntimeException {
        public JobCancelledException() {
            super("Cancelled");
        }
    }

    private final JobStore store;
    private final ExecutorService executor;
    private boolean closed;

    public JobRunner(JobStore store, int workers) throws SQLException {
        this.store = store;
        this.executor = Executors.newFixedThreadPool(workers, runnable -> {
            Thread thread = new Thread(runnable, "studio-job");
            thread.setDaemon(true);
            return thread;
        });
        store.markInterrupted();
    }

    public String submit(String kind, String title, JobTask task) throws SQLException {
        return submit(kind, title, task, () -> { });
    }

    /** The onSkipped action runs when the job is cancelled while queued, so its task never starts. */
    public synchronized String submit(String kind, String title, JobTask task, Runnable onSkipped) throws SQLException {
        if (closed) throw new IllegalStateException("The job runner is closed");
        String id = store.create(kind, title);
        executor.execute(() -> execute(id, task, onSkipped));
        return id;
    }

    /** Forgets the ended jobs of these kinds and their logs; a job that is queued or running stays. */
    public int deleteFinished(java.util.List<String> kinds) throws SQLException {
        return store.deleteFinished(kinds);
    }

    /** The status after the request: CANCELLED for a queued job, RUNNING for one that must now stop itself. */
    public String cancel(String jobId) throws SQLException {
        return store.requestCancel(jobId);
    }

    private void execute(String id, JobTask task, Runnable onSkipped) {
        try {
            if (!store.start(id)) {
                onSkipped.run();
                return;
            }
            Context context = new Context(id);
            try {
                task.run(context);
                store.finish(id, "DONE", null);
            } catch (JobCancelledException e) {
                store.finish(id, "CANCELLED", "Cancelled");
            } catch (Exception e) {
                context.log("Failed: " + e);
                store.finish(id, "FAILED", e.toString());
            }
        } catch (SQLException e) {
            System.err.println("Job " + id + ": the job record could not be written: " + e.getMessage());
        }
    }

    private final class Context implements JobContext {
        private final String id;
        private final AtomicInteger seq = new AtomicInteger();

        Context(String id) {
            this.id = id;
        }

        @Override
        public String jobId() {
            return id;
        }

        @Override
        public void log(String line) {
            try {
                store.log(id, seq.incrementAndGet(), line);
            } catch (SQLException e) {
                System.err.println("Job " + id + ": log line lost: " + e.getMessage());
            }
        }

        @Override
        public void progress(int done, int total, String message) {
            try {
                store.progress(id, done, total, message);
            } catch (SQLException e) {
                System.err.println("Job " + id + ": progress lost: " + e.getMessage());
            }
        }

        @Override
        public boolean cancelled() {
            try {
                return store.cancelRequested(id);
            } catch (SQLException e) {
                return false;
            }
        }

        @Override
        public void checkCancelled() {
            if (cancelled()) throw new JobCancelledException();
        }
    }

    /** Stops taking work and gives running tasks a few seconds; whatever is still open is marked INTERRUPTED. */
    @Override
    public void close() {
        synchronized (this) {
            closed = true;
        }
        executor.shutdownNow();
        try {
            executor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            try {
                store.markInterrupted();
            } catch (SQLException e) {
                System.err.println("Open jobs could not be marked interrupted: " + e.getMessage());
            }
        }
    }
}
