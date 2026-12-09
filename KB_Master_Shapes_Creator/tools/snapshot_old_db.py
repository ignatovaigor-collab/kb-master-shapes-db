"""Read-only snapshot of the old inheritance DB, plus a same-source check against a new build.

Usage: python snapshot_old_db.py <old.db> <old_build_id> <new_build_dir> <output.json>
"""
import collections
import hashlib
import json
import sqlite3
import sys
from pathlib import Path

db_path, build_id, new_build, output = sys.argv[1:5]
new_build = Path(new_build)

con = sqlite3.connect("file:" + Path(db_path).as_posix() + "?mode=ro", uri=True, timeout=60)
con.row_factory = sqlite3.Row
con.execute("PRAGMA query_only=ON")


def rows(sql, *args):
    return con.execute(sql, args).fetchall()


tables = [r[0] for r in rows("select name from sqlite_master where type='table' and name not like 'sqlite_%' order by name")]
counts = {t: con.execute(f'select count(*) from "{t}"').fetchone()[0] for t in tables}

validations = [
    {"name": r["validation_name"], "status": r["status"], "expected": r["expected_count"], "actual": r["actual_count"]}
    for r in rows("select validation_name, status, expected_count, actual_count from ref_build_validation where build_id=? order by validation_name", build_id)
]


def digest(values):
    h = hashlib.sha256()
    for v in values:
        h.update(v.encode("utf-8"))
        h.update(b"\n")
    return h.hexdigest()


shape_ids = [r[0] for r in rows("select shape_id from ref_table_shape where build_id=? order by shape_id", build_id)]
anchor_ids = [r[0] for r in rows("select anchor_id from ref_cell_anchor where build_id=? order by anchor_id", build_id)]
shapes_by_family = {r[0]: [r[1], r[2]] for r in rows(
    "select family, count(*), sum(occurrence_count) from ref_table_shape where build_id=? group by family order by family", build_id)}

old_docs = {(r["source_title"], r["form_code"]): r["source_hash"] for r in rows(
    "select source_title, form_code, source_hash from ref_document where build_id=?", build_id)}
old_artifacts = collections.Counter(
    (r["source_title"], r["artifact_type"], r["sha256"], r["size_bytes"]) for r in rows(
        "select source_title, artifact_type, sha256, size_bytes from ref_source_artifact where build_id=? and artifact_type<>'ENRICHED'", build_id))

source = json.loads((new_build / "source_manifest.json").read_text(encoding="utf-8"))
enrichment = json.loads((new_build / "enrichment_manifest.json").read_text(encoding="utf-8"))
new_artifacts = collections.Counter(
    (p["title"], a["artifactType"], a["sha256"], a["sizeBytes"]) for p in source["packages"] for a in p["artifacts"])
new_docs = {(d["title"], d["documentCode"]): d.get("htmlSourceSha256") for d in enrichment["documents"] if d.get("status") == "OK"}

check = {
    "documents_old": len(old_docs),
    "documents_new": len(new_docs),
    "document_keys_equal": set(old_docs) == set(new_docs),
    "html_source_hash_equal": sum(1 for k, v in old_docs.items() if new_docs.get(k) == v),
    "artifacts_old_non_enriched": sum(old_artifacts.values()),
    "artifacts_new": sum(new_artifacts.values()),
    "artifact_multisets_equal": old_artifacts == new_artifacts,
    "artifacts_only_in_old": sum((old_artifacts - new_artifacts).values()),
    "artifacts_only_in_new": sum((new_artifacts - old_artifacts).values()),
    "lineage_parent_present": ("Compilations", "AID-201") in new_docs,
}

baseline = {
    "database": str(Path(db_path)),
    "build_id": build_id,
    "user_version": con.execute("PRAGMA user_version").fetchone()[0],
    "row_counts": counts,
    "validations": validations,
    "shape_count": len(shape_ids),
    "shape_ids_sha256": digest(shape_ids),
    "anchor_count": len(anchor_ids),
    "anchor_ids_sha256": digest(anchor_ids),
    "shapes_by_family": shapes_by_family,
    "same_source_check_against": str(new_build),
    "same_source_check": check,
}
Path(output).parent.mkdir(parents=True, exist_ok=True)
Path(output).write_text(json.dumps(baseline, indent=2), encoding="utf-8")
print(json.dumps({k: baseline[k] for k in ("user_version", "shape_count", "anchor_count", "shape_ids_sha256", "anchor_ids_sha256")}, indent=2))
print("validations:", len(validations), "passed:", sum(1 for v in validations if v["status"] == "PASSED"))
print(json.dumps(check, indent=2))
