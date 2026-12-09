"""Compares a KB_InputPackageProcessor build with a reference build (read-only).

Usage: python verify_against_baseline.py <reference_build_dir> <new_build_dir>

Enriched JSON is compared after masking the fields that are random or time based
(document.id, document.created_at, document.html_enriched_at).
"""
import json
import sys
from pathlib import Path

MASKED = ("id", "created_at", "html_enriched_at")
STAT_FIELDS = ("mode", "status", "objects", "comments", "relationships", "htmlObjects", "tablesMatched",
               "rowsEnriched", "cellsEnriched", "inputControls", "sectionParts", "crossReferences",
               "numLevelElements", "warnings", "actualGroundTruthRules", "expectedGroundTruthRules",
               "semanticRulesMatch")
AUDIT_FIELDS = ("status", "expectedDocuments", "documentsAudited", "expectedGroundTruthRules",
                "actualGroundTruthRules", "parameterGroups", "parameters", "providedValues", "objectReferences",
                "resolvedObjectReferences", "unresolvedObjectReferences", "canonicalObjects", "htmlObjects",
                "sourceInputControls", "canonicalInputControls", "comments", "relationships",
                "enrichmentWarnings", "copiedArtifacts", "copiedBytes", "metadataFiles", "entityAndRiskFiles")


def load(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def masked(document):
    document = dict(document)
    meta = dict(document.get("document", {}))
    for key in MASKED:
        meta.pop(key, None)
    document["document"] = meta
    return document


def main(reference, new):
    reference, new = Path(reference), Path(new)
    problems = []

    ref_files = {p.relative_to(reference / "Enriched").as_posix() for p in (reference / "Enriched").rglob("*_enriched.json")}
    new_files = {p.relative_to(new / "Enriched").as_posix() for p in (new / "Enriched").rglob("*_enriched.json")}
    print(f"enriched files: reference={len(ref_files)} new={len(new_files)}")
    for name in sorted(ref_files - new_files):
        problems.append(f"missing in new: {name}")
    for name in sorted(new_files - ref_files):
        problems.append(f"extra in new: {name}")

    differing = 0
    for name in sorted(ref_files & new_files):
        if masked(load(reference / "Enriched" / name)) != masked(load(new / "Enriched" / name)):
            differing += 1
            problems.append(f"enriched JSON differs: {name}")
    print(f"enriched JSON identical after masking: {len(ref_files & new_files) - differing}/{len(ref_files & new_files)}")

    ref_enrich, new_enrich = load(reference / "enrichment_manifest.json"), load(new / "enrichment_manifest.json")
    ref_docs = {(d["title"], d["documentCode"]): d for d in ref_enrich["documents"]}
    new_docs = {(d["title"], d["documentCode"]): d for d in new_enrich["documents"]}
    if ref_docs.keys() != new_docs.keys():
        problems.append("enrichment manifest document sets differ")
    for key in sorted(ref_docs.keys() & new_docs.keys()):
        for field in STAT_FIELDS:
            if ref_docs[key].get(field) != new_docs[key].get(field):
                problems.append(f"enrichment stat {field} differs for {key}: "
                                f"{ref_docs[key].get(field)} vs {new_docs[key].get(field)}")
    for field in ("status", "expectedDocuments", "enrichedDocuments", "pairedDocuments", "htmlOnlyDocuments",
                  "skippedWordOnlyDocuments", "failedDocuments", "expectedGroundTruthRules",
                  "actualGroundTruthRules", "totalWarnings"):
        if ref_enrich[field] != new_enrich[field]:
            problems.append(f"enrichment total {field}: {ref_enrich[field]} vs {new_enrich[field]}")

    ref_audit = load(reference / "validation" / "completeness_manifest.json")
    new_audit = load(new / "validation" / "completeness_manifest.json")
    for field in AUDIT_FIELDS:
        if ref_audit[field] != new_audit[field]:
            problems.append(f"audit {field}: {ref_audit[field]} vs {new_audit[field]}")
    if ref_audit["referenceResolutionByType"] != new_audit["referenceResolutionByType"]:
        problems.append("audit referenceResolutionByType differs")
    if load(reference / "validation" / "unresolved_references.json") != load(new / "validation" / "unresolved_references.json"):
        problems.append("unresolved_references.json differs")

    ref_src, new_src = load(reference / "source_manifest.json")["totals"], load(new / "source_manifest.json")["totals"]
    for field in ref_src:
        if ref_src[field] != new_src[field]:
            problems.append(f"source totals {field}: {ref_src[field]} vs {new_src[field]}")

    print(f"differences: {len(problems)}")
    for problem in problems[:40]:
        print("  - " + problem)
    return 0 if not problems else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1], sys.argv[2]))
