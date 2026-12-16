/**
 * KB_Rule_Matcher (stage 2): places the parent's rule instances on the target document.
 *
 * <p>Done (stage 2a, no LLM): {@link com.knowledgecoach.kb.assigner.rulematcher.RuleMatcher} runs the Studio's
 * deterministic transfer engine, the direct-parent path of Word2HTML.inheritance.InheritanceEngine: global table, row
 * and cell alignment to the selected parent, parameter mapping, control reconstruction proposals, gates and rule
 * eligibility, and bundle placements for tables that fall back to corpus evidence. The KB is read-only; every result
 * goes to the run database through RunWriter, with the stable keys next to the KB integer keys. The classes keep the
 * Studio's names so they can be compared with the originals; the holdout options and the no-parent path are not carried.
 * A rule parameter that points into another KB form (mapping method PRESERVE_EXTERNAL_REFERENCE) is also looked up by
 * {@code ForeignReferenceResolver}: the title document whose parent is that form (from the sibling index) is aligned with
 * the form and the same cell is recorded in {@code run_foreign_reference} with a status and a score.
 *
 * <p>Done (LLM pass 1, sub-packages): {@code packet} builds the judgement packets from the run database, the KB, the prepared
 * target, the rule catalog and the rule cards (Studio: JudgementPacketBuilder, ReferenceTableContextService); {@code judgement}
 * holds the Azure client, prompt catalog, validator, store and the chunk runner (Studio: JudgementService and its store).
 * A chunk is retried, then split in two, and every call, response and decision is stored in the judgement_* tables.
 *
 * <p>Done (LLM pass 2, {@code extension}): finds the rows of a new document that a rule placed on some rows by pass 1 might
 * also belong on (dense in the KB table: at least 3 rows and 0.9 of its body rows), sends them with examples in one packet
 * and stores the model's ASSIGN, REJECT or UNCERTAIN with a confidence. It is a new pass, ported from the experiment's
 * scripts (ext_candidates.py, run_ext.py), and runs behind the same runner with its own prompt, schema and validator. Its
 * decisions are advisory; the consolidator decides which of them to accept (the policy is HIGH confidence only).
 *
 * <p>Done (LLM pass 3, {@code suggestion}): offers rules that pass 1 and 2 did not place, one decision per table, with
 * guards against rule types that do the same job and against low-confidence cards without a quoted author comment.
 * Details are in the package note of each sub-package: {@code packet}, {@code judgement}, {@code extension}, {@code suggestion},
 * {@code markup}.
 *
 * <p>Done (LLM pass 4, {@code markup}): decides which target cells get an input control and which rows are child rows, from
 * the KB tables' markup and the applied placements; the consolidator applies the usable entries at a policy and the export
 * writes them into the HTML.
 */
package com.knowledgecoach.kb.assigner.rulematcher;
