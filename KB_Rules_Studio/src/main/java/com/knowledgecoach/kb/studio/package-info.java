/**
 * KC Rules Studio: a local web tool that drives the KB build and the rule assignment of the other modules.
 *
 * <p>{@link com.knowledgecoach.kb.studio.Main} starts {@code server.StudioServer} with the settings of
 * {@link StudioConfig} (command line first, then STUDIO_* variables). {@link AzureStatus} tells the UI whether Azure
 * OpenAI is configured by reading the same file and AZURE_OPENAI_* variables as the assigner's LlmSettings; it returns
 * no key and no endpoint. The Studio holds no rules logic: it starts the processor, shapes and assigner jars as jobs
 * and reads their files and databases.
 *
 * <p>Sub-packages: {@code server} (HTTP, API, guard), {@code jobs} (background work and studio.db), {@code kb} (Knowledge
 * Base workspace), {@code assign} (Assign workspace), {@code instructions} (prompts and rule cards the model gets).
 *
 * <p>Contracts: the server listens on 127.0.0.1 only; no setting, route or log line holds a secret; a bad setting exits
 * with 1. Tests: StudioConfigTest, AzureStatusTest and the tests of each sub-package.
 */
package com.knowledgecoach.kb.studio;
