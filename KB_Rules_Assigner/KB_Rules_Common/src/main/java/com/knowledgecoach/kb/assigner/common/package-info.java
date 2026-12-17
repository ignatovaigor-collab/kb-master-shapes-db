/**
 * KB_Rules_Common: what all three stages share. It holds the read-only door to the KB database ({@link
 * com.knowledgecoach.kb.assigner.common.KbDatabase}) and the run database with its own migrations ({@link
 * com.knowledgecoach.kb.assigner.common.RunDatabase}). {@link com.knowledgecoach.kb.assigner.common.Placeholders} tells a
 * content-control placeholder ("Choose an item") from real cell text for the markup validator and the HTML writer.
 *
 * <p>Boundaries. The KB database is built by KB_Master_Shapes_Creator and is only read here; its schema is frozen
 * (V1..V11), so the supported range is a constant and an unsupported version stops the run. The run database is a
 * separate SQLite file with its own migrations (table {@code assigner_schema_version}). SQLite cannot enforce a
 * foreign key into another file, so run tables keep the KB's integer keys as plain values next to stable keys (form
 * code, canonical id, rule instance id, shape id, bundle key) that survive a KB rebuild. {@code
 * RunDatabase.verify()} fails when a run table references a table that is not in the run file.
 *
 * <p>Build status. A KB build with status VALIDATING may only be used for shadow runs; STAGING, FAILED and SUPERSEDED
 * builds are refused.
 *
 * <p>Planned here (later phases): the parent decision and assignment hand-off records, the LLM client and settings,
 * the pass runner shared by the Final Judgement and extension passes, and the rule-name mapping loader.
 */
package com.knowledgecoach.kb.assigner.common;
