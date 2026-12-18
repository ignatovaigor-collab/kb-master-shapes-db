/**
 * Assign: the Assign workspace: register a title package, prepare it, assign rules to its documents, read the results.
 *
 * <p>{@link com.knowledgecoach.kb.studio.assign.TitleService} registers a title package and prepares it (copy,
 * processor run, target list) under work/titles/&lt;id&gt;/root; {@link TitleStore} keeps titles and the stage of each
 * target in studio.db. {@link AssignService} drives one document: rank parents, confirm one, assign, read results,
 * export. It also summarises the results of every document of a title ({@code resultsSummary}: the summary of each
 * consolidated file, model time, tokens). It runs the assigner jar's commands as jobs and reads their files;
 * {@link RunProgress} and {@link LlmCallLog} read the run database, read-only, for the progress bar, the summary's time
 * and tokens, and the debug view of the calls to the model. For a rule that
 * points into another KB form it writes the title's sibling index (documents with a confirmed parent) for the assigner.
 *
 * <p>Tool launching: {@link ToolRunner} builds the java command and turns a stop into a cancelled job through
 * {@link ToolLauncher}, the only way it starts the other modules' jars (the KB is passed to them as --kb-db);
 * {@link ProcessLauncher} is the real one (separate process,
 * output merged into the log). Safety: {@link Names} cleans names and texts from the browser before they reach a path
 * or a command line; {@link FileTools} copies and deletes only inside paths it is given (links skipped, 20,000 files at
 * most); {@link FolderOpener} and {@link ExplorerFolderOpener} open a work folder on the server machine, with a path the
 * server built.
 *
 * <p>Contracts: one action at a time per document; assigning needs a CONFIRMED parent and a configured Azure model; the
 * command is java, the jar, then plain arguments, so no value is read as shell syntax. Tests with a fake launcher and
 * folder opener: TitleServiceTest, AssignFlowTest. Others: ProcessLauncherTest (real launcher), RunProgressTest and
 * LlmCallLogTest (read a run database).
 */
package com.knowledgecoach.kb.studio.assign;
