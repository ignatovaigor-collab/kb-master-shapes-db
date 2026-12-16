/**
 * The records the stages hand to each other, written as JSON files: the ranked parent candidates and the parent decision
 * (stage 1 to stage 2). Later: the assignments (stage 2 to stage 3) and the consolidated result.
 *
 * <p>Each record carries a schema name with a version ({@code parent-decision/1}); a reader fails on an unknown field, so a
 * changed record is noticed instead of silently losing data. A parent decision records who chose the parent
 * (CONFIRMED by an analyst, RECOMMENDED by ranking, or NO_VALID_PARENT) because lineage is an analyst decision, and the KB
 * build it was made against.
 *
 * <p>{@link SiblingIndex} lists the documents of one title with their confirmed KB parent. A reference from a rule into
 * another KB form is resolved through it: the title document whose parent is that form is the new edition of it.
 */
package com.knowledgecoach.kb.assigner.common.handoff;
