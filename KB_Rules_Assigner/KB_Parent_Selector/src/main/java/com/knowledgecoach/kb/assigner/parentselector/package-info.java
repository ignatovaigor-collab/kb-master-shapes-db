/**
 * KB_Parent_Selector (stage 1): chooses the KB document whose rules a new target document inherits.
 *
 * <p>Flow. {@link com.knowledgecoach.kb.assigner.parentselector.KbParentCatalog} loads the documents and canonical table
 * profiles of one KB build; {@link com.knowledgecoach.kb.assigner.parentselector.ParentRanker} scores every KB document
 * against the target's tables (form code, configured mapping, text and structure); {@link
 * com.knowledgecoach.kb.assigner.parentselector.ParentPolicy} turns the ranking into a {@code ParentDecision}: RECOMMENDED
 * (top-ranked, not confirmed), CONFIRMED (an analyst named the parent) or NO_VALID_PARENT.
 *
 * <p>Parity. The SQL, the table comparison and the scoring are moved from the Studio's ReferenceRepository and must give
 * the same ranking; the two things the Studio hard-coded (the "Compilations" bonus and the five target-to-parent
 * mappings) are now {@code KB_Config/parent_ranking.json}. Parity against the Studio is checked by the parent-ranking
 * parity run described in the module note.
 *
 * <p>Not implemented yet: the loopback HTML page on which an analyst confirms a parent. Lineage stays an analyst decision;
 * the page will only call {@code ParentPolicy.confirm} or {@code noValidParent} and write the decision file.
 */
package com.knowledgecoach.kb.assigner.parentselector;
