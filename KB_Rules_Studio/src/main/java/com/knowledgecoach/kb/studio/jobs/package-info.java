/**
 * Jobs: background work of the Studio and its own small database, studio.db.
 *
 * <p>{@link com.knowledgecoach.kb.studio.jobs.JobRunner} runs long work (a processor build, a rule judgement) in the
 * background; the HTTP API submits a task and the UI polls the job record. {@link JobStore} reads and writes job
 * records and their log lines. {@link StudioDatabase} is the SQLite file that holds them, in the work folder, apart from
 * the KB (read-only) and the assigner's run database.
 *
 * <p>Contracts: a task polls checkCancelled(); jobs still open at startup become INTERRUPTED; nothing retries a failed
 * job. A state change applies only from the state it expects, so a cancelled job never starts or finishes again.
 * StudioDatabase.open() creates or migrates the file and refuses a newer schema version than the code knows; the other
 * Studio stores (title, KB, instruction) keep their tables in the same file through its migrations.
 *
 * <p>Tests: JobRunnerTest.
 */
package com.knowledgecoach.kb.studio.jobs;
