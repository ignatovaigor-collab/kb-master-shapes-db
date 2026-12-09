"""Read-only logical comparison of two reference databases.

Rows are compared by value, not by position: build ID, timestamps, path columns and stage-table
surrogate keys are ignored, and JSON columns are compared as canonical JSON.

Usage:
  python compare_dbs.py OLD.db OLD_BUILD NEW.db NEW_BUILD --groups schema,import,lineage [--detail 5] [--json out.json]
"""
import argparse
import hashlib
import json
import re
import sqlite3
import sys
import time

GROUPS = {
    "import": [
        "ref_source_artifact", "ref_document", "ref_document_alias", "ref_document_object",
        "ref_object_attribute", "ref_input_control", "ref_input_option", "ref_object_relationship",
        "ref_form_association", "ref_rule_catalog_snapshot", "ref_rule_instance",
        "ref_rule_parameter_group", "ref_rule_parameter", "ref_metadata_entry", "ref_comment",
        "ref_comment_anchor"],
    "lineage": ["ref_document_lineage_edge", "ref_external_lineage_edge"],
    "routing": ["ref_family_route", "ref_shared_membership"],
    "templates": ["ref_table_shape", "ref_table_shape_source", "ref_table_shape_rule",
                  "ref_cell_anchor", "ref_cell_anchor_rule"],
    "invariance": ["ref_rule_invariance", "ref_rule_transfer_eligibility"],
    "scope": ["ref_rule_scope_eligibility", "ref_rule_catalog_reconciliation"],
    "recipes": ["ref_rule_recipe", "ref_rule_recipe_scope_eligibility"],
    "bundles": ["ref_rule_transfer_bundle", "ref_rule_transfer_bundle_component",
                "ref_rule_transfer_bundle_scope_eligibility"],
}

VOLATILE = {"build_id", "created_at", "validated_at", "published_at", "occurred_at", "evaluated_at"}
PATHS = {"ref_source_artifact": {"source_path", "snapshot_path", "modified_at"}, "ref_document": {"source_path"}}
SURROGATE = {
    "ref_table_shape_source": {"shape_source_pk"}, "ref_table_shape_rule": {"shape_rule_pk"},
    "ref_cell_anchor_rule": {"anchor_rule_pk"}, "ref_rule_invariance": {"invariance_pk"},
    "ref_rule_transfer_eligibility": {"eligibility_pk"}, "ref_rule_scope_eligibility": {"scope_eligibility_pk"},
    "ref_rule_catalog_reconciliation": {"reconciliation_pk"},
}
# Enriched files are regenerated with new IDs and timestamps; only these three JSON keys differ.
DOCUMENT_JSON_MASK = {"id", "created_at", "html_enriched_at"}
ENRICHED_ARTIFACT_MASK = {"sha256", "size_bytes"}
# The first validator version named nine census checks differently (and as blocking); counts are equal.
VALIDATION_ALIASES = {
    "publication_bundles": "publication_rule_transfer_bundle",
    "publication_comments": "publication_comment",
    "publication_controls": "publication_input_control",
    "publication_objects": "publication_document_object",
    "publication_options": "publication_input_option",
    "publication_parameter_groups": "publication_rule_parameter_group",
    "publication_parameters": "publication_rule_parameter",
    "publication_recipes": "publication_rule_recipe",
    "publication_table_occurrences": "publication_table_shape_source",
}


def connect(path):
    con = sqlite3.connect("file:" + path.replace("\\", "/") + "?mode=ro", uri=True, timeout=60)
    con.execute("PRAGMA query_only=ON")
    return con


def columns(con, table):
    return con.execute(f'pragma table_info("{table}")').fetchall()


def selected(con, table):
    excluded = VOLATILE | PATHS.get(table, set()) | SURROGATE.get(table, set())
    return [c[1] for c in columns(con, table) if c[1] not in excluded]


def key_columns(con, table, selected_cols):
    pk = sorted((c for c in columns(con, table) if c[5] > 0), key=lambda c: c[5])
    return [c[1] for c in pk if c[1] in selected_cols]


def canonical(value):
    try:
        return json.dumps(json.loads(value), sort_keys=True, separators=(",", ":"), ensure_ascii=False)
    except (TypeError, ValueError):
        return value


def normalize(table, cols, row):
    values = list(row)
    index = {name: i for i, name in enumerate(cols)}
    for name, i in index.items():
        if name.endswith("_json") and isinstance(values[i], str):
            if table == "ref_document" and name == "raw_document_json":
                try:
                    data = json.loads(values[i])
                    for key in DOCUMENT_JSON_MASK:
                        data.pop(key, None)
                    values[i] = json.dumps(data, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
                    continue
                except ValueError:
                    pass
            if table == "ref_source_artifact" and name == "raw_metadata_json":
                try:
                    data = json.loads(values[i])
                    data.pop("absolutePath", None)
                    data.pop("modifiedAt", None)
                    values[i] = json.dumps(data, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
                    continue
                except ValueError:
                    pass
            values[i] = canonical(values[i])
    if table == "ref_source_artifact" and values[index["artifact_type"]] == "ENRICHED":
        for name in ENRICHED_ARTIFACT_MASK:
            if name in index:
                values[index[name]] = None
    return values


def digest(values):
    h = hashlib.sha256()
    for v in values:
        if v is None:
            h.update(b"\x00")
        else:
            h.update(b"\x02")
            h.update(str(v).encode("utf-8"))
        h.update(b"\x1f")
    return h.digest()


def scan(con, table, build, collect):
    cols = selected(con, table)
    keys = key_columns(con, table, cols)
    order = keys or cols
    sql = (f'SELECT {",".join(chr(34) + c + chr(34) for c in cols)} FROM "{table}" WHERE build_id=? '
           f'ORDER BY {",".join(chr(34) + c + chr(34) for c in order)}')
    total = hashlib.sha256()
    count = 0
    rows = {}
    cur = con.execute(sql, (build,))
    cur.arraysize = 5000
    key_idx = [cols.index(k) for k in keys]
    for row in cur:
        values = normalize(table, cols, row)
        d = digest(values)
        total.update(d)
        count += 1
        if collect:
            key = tuple(row[i] for i in key_idx) if keys else d
            rows[key] = (d, values)
    return count, total.hexdigest(), rows, cols, keys


def compare_table(old, old_build, new, new_build, table, detail):
    result = {"table": table}
    oc, of, _, ocols, okeys = scan(old, table, old_build, False)
    nc, nf, _, ncols, _ = scan(new, table, new_build, False)
    result.update(old_rows=oc, new_rows=nc, match=(oc == nc and of == nf and ocols == ncols))
    if result["match"] or detail == 0:
        return result
    _, _, orows, _, _ = scan(old, table, old_build, True)
    _, _, nrows, _, _ = scan(new, table, new_build, True)
    only_old = [k for k in orows if k not in nrows]
    only_new = [k for k in nrows if k not in orows]
    different = [k for k in orows if k in nrows and orows[k][0] != nrows[k][0]]
    result.update(only_old=len(only_old), only_new=len(only_new), different=len(different), samples=[])
    for k in different[:detail]:
        diffs = {c: [str(a)[:120], str(b)[:120]]
                 for c, a, b in zip(ocols, orows[k][1], nrows[k][1]) if a != b}
        result["samples"].append({"key": [str(x)[:60] for x in k] if isinstance(k, tuple) else "row", "columns": diffs})
    for label, keys_, source in (("only_old_sample", only_old, orows), ("only_new_sample", only_new, nrows)):
        result[label] = [[str(x)[:60] for x in k] if isinstance(k, tuple) else "row" for k in keys_[:detail]]
    return result


def compare_schema(old, new):
    def load(con):
        out = {}
        for typ, name, sql in con.execute("select type,name,sql from sqlite_master where name not like 'sqlite_%'"):
            out[(typ, name)] = re.sub(r"\s+", " ", sql or "").strip()
        return out
    a, b = load(old), load(new)
    return {
        "table": "schema (tables, indexes)", "old_rows": len(a), "new_rows": len(b),
        "match": a == b,
        "only_old": sorted(k[1] for k in a if k not in b),
        "only_new": sorted(k[1] for k in b if k not in a),
        "different": sorted(k[1] for k in a if k in b and a[k] != b[k]),
    }


def compare_validations(old, old_build, new, new_build):
    sql = "select validation_name,status,expected_count,actual_count from ref_build_validation where build_id=?"
    a = {VALIDATION_ALIASES.get(r[0], r[0]): r[1:] for r in old.execute(sql, (old_build,))}
    b = {r[0]: r[1:] for r in new.execute(sql, (new_build,))}
    missing_in_old = sorted(k for k in b if k not in a)
    different = sorted(k for k in b if k in a and a[k] != b[k])
    return {
        "table": "ref_build_validation (names present in new)", "old_rows": len(a), "new_rows": len(b),
        "match": not missing_in_old and not different,
        "not_in_old": missing_in_old, "different": different,
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("old_db")
    parser.add_argument("old_build")
    parser.add_argument("new_db")
    parser.add_argument("new_build")
    parser.add_argument("--groups", required=True)
    parser.add_argument("--detail", type=int, default=5)
    parser.add_argument("--json")
    args = parser.parse_args()

    old, new = connect(args.old_db), connect(args.new_db)
    results = []
    for group in args.groups.split(","):
        started = time.time()
        if group == "schema":
            results.append(compare_schema(old, new))
        elif group == "validations":
            results.append(compare_validations(old, args.old_build, new, args.new_build))
        elif group in GROUPS:
            for table in GROUPS[group]:
                results.append(compare_table(old, args.old_build, new, args.new_build, table, args.detail))
        else:
            sys.exit(f"Unknown group {group}")
        print(f"[{group}] {time.time() - started:.0f}s", file=sys.stderr)

    width = max(len(r["table"]) for r in results)
    for r in results:
        print(f'{r["table"]:{width}}  old={r.get("old_rows", 0):>10,}  new={r.get("new_rows", 0):>10,}  '
              f'{"MATCH" if r["match"] else "DIFFERENT"}')
        if not r["match"]:
            extra = {k: v for k, v in r.items() if k not in ("table", "old_rows", "new_rows", "match")}
            print("    " + json.dumps(extra, ensure_ascii=False)[:1500])
    failures = [r["table"] for r in results if not r["match"]]
    print(f"\n{len(results) - len(failures)}/{len(results)} match" + (f"; DIFFERENT: {failures}" if failures else ""))
    if args.json:
        with open(args.json, "w", encoding="utf-8") as f:
            json.dump(results, f, indent=2, ensure_ascii=False)
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
