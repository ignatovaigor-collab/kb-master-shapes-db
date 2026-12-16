/**
 * Pass 2, extension: asks whether a rule that pass 1 placed on some rows also belongs on other rows of the same table.
 *
 * <p>{@link com.knowledgecoach.kb.assigner.rulematcher.extension.ExtensionCandidates} reads an {@link ExtensionInput}
 * (the chunk packets and usable decisions of a finished placement job) and builds an {@link ExtensionPlan}. A rule
 * qualifies when the KB table carries it on at least {@code minKbRows} body rows (default 3) and on at least
 * {@code density} of them (default 0.9); both are in {@link ExtensionConfig}, with the chunk size. A candidate is one
 * rule on one row of one table. {@link ExtensionPacketSource} splits the plan into chunks, each with its tables, rules
 * and examples; {@link ExtensionValidator} checks that every candidate was decided once and none was invented.
 *
 * <p>Contracts: a packet holds the target's visible text, comments, rule definitions and candidates with examples only;
 * no answer key and no engine result. The decision's itemId is the candidate id, so the store keys it like a pass-1
 * item. Decisions are ASSIGN, REJECT or UNCERTAIN with a confidence and are advisory: the consolidator accepts only
 * HIGH confidence. Ported from the experiment's ext_candidates.py and run_ext.py, minus the answer-key labels.
 *
 * <p>Relations: runs behind the shared runner of the {@code judgement} package (PassSpec.EXTENSION).
 * Tests: ExtensionCandidatesTest, ExtensionValidatorTest.
 */
package com.knowledgecoach.kb.assigner.rulematcher.extension;
