/**
 * Kb: the Knowledge Base workspace: input packages, the pipeline that makes a new KB build, and the KB in use.
 *
 * <p>{@link com.knowledgecoach.kb.studio.kb.KbPackages} keeps the input packages of the Studio's own processor root
 * (list, add a copy of a folder, remove; a package folder is named &lt;name&gt;_input). {@link KbPipelineService} makes a
 * new build from them: processor, shapes (twice), verify, validate, then check and publish, each step started as a
 * job. {@link KbStore} keeps the pipelines, their steps and one setting in studio.db. {@link KbSelection} says which KB
 * database the Assign workspace reads: the one given at start, or one a pipeline made.
 *
 * <p>Contracts: the source folder of a package is only read; nothing changes while a KB job runs; one KB job at a time;
 * publishing needs an approval and the typed build id. A kept selection whose file is gone falls back to the start-up
 * database. A step row exists only once the step was started.
 *
 * <p>Relations: uses {@code jobs} and the tool runner of {@code assign}; AssignService asks KbSelection for every
 * command it starts. Tests: KbFlowTest.
 */
package com.knowledgecoach.kb.studio.kb;
