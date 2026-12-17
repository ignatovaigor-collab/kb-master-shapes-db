/**
 * Markup (LLM pass 4): which target cells get an input control, of which kind, and which target rows are child rows.
 *
 * <p>{@link com.knowledgecoach.kb.assigner.rulematcher.markup.PlacedRules} groups the applied placements of a consolidated
 * result by target table and records, for each parameter, the KB cell it came from. {@link MarkupPacketSource} turns that
 * into one packet per window of rows of a table: the target rows, the placed rules, the KB tables to learn from (with the
 * control of each cell and the level and parent of each row) and the author's comments. {@link MarkupValidator} checks a
 * response: no control on a header row (one the document types header; row 1 is judged like any other row) or on a cell
 * that shows text (a content-control placeholder such as "Choose an item" is not text), a SELECT only with a real KB drop-down to clone,
 * the KB kind for a cell a rule uses, a parent row before the child with level + 1. {@link MarkupConfig} holds the size
 * limits.
 *
 * <p>Contracts: the model never writes the target, the KB or the HTML and never invents a drop-down list: a SELECT names
 * the KB cell to copy it from. Only tables that have an applied placement are sent; a table with no placed rule is
 * reported as not covered. An entry that breaks a rule is stored with a flag and is not usable; the stored decisions
 * (verdict CONTROL or HIERARCHY, one row per entry) are merged by the consolidator ({@code MarkupMerger}), which applies the
 * usable ones at the confidence policy; the export writes the applied ones into the HTML.
 * Windows are independent calls: a parent row before the judged rows cannot be checked for its level (any level of 1 or
 * more is accepted), so the merge checks the whole chain of a table. A rule cell's KB kind
 * from a rule signature (NUMBER, TARGET) accepts its refinements. The limits of {@link MarkupConfig} (80 judged rows, 3 KB
 * tables) are not options of the command yet.
 *
 * <p>Relations: runs behind the shared runner of the {@code judgement} package (PassSpec.MARKUP, prompt mk-2); the KB side
 * comes from {@code packet.KbTableMarkup} and the target side from {@code packet.TargetFacts}.
 * Tests: PlacedRulesTest, MarkupPacketSourceTest, MarkupValidatorTest.
 */
package com.knowledgecoach.kb.assigner.rulematcher.markup;
