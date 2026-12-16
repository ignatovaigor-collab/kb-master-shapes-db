/**
 * Judgement: the LLM runner shared by all passes, with the Azure client, prompts, validators and the store.
 *
 * <p>{@link com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementRunner} takes the packets of a
 * {@code PacketSource}, sends each chunk through a {@link ChatClient} ({@link AzureChatClient} in production, a fake
 * that replays responses in tests), checks the response with a {@link ResponseValidator}, retries a failing chunk
 * MAX_TRIES times, then splits it in two (twice at most), and stores everything through {@link JudgementStore}.
 * {@link PassSpec} holds what differs per pass: PLACEMENT (pass 1), EXTENSION (pass 2), SUGGESTION (pass 3), MARKUP (pass 4;
 * its unit is one table window, so a chunk is never split).
 * {@link PromptCatalog} loads the versioned system prompt and schema of a pass; every result records version and hash.
 *
 * <p>Contracts: the model never writes to the KB, the target or the HTML. The key from {@link LlmSettings} (git-ignored
 * KB_Config/AzureOpenAI.config, overridable by AZURE_OPENAI_ENDPOINT and _API_KEY) goes only into the api-key header of
 * an https request and appears in no result, message or toString. {@link JudgementValidator} (pass 1) fails a chunk on
 * blocking problems and turns the rest into flags. The store opens a short-lived WAL connection per call, so worker
 * threads can write at the same time; its tables are the judgement_* tables of the run database.
 *
 * <p>Tests: JudgementRunnerTest, JudgementValidatorTest, PromptCatalogTest, LlmSettingsTest.
 */
package com.knowledgecoach.kb.assigner.rulematcher.judgement;
