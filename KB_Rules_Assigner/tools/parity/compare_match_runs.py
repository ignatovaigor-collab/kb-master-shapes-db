"""Parity check for the matcher: compares one Studio run (old KB) with one matcher run (new run database).

Usage: python compare_match_runs.py OLD_KB_DB OLD_RUN_ID NEW_RUN_DB NEW_RUN_ID
Both databases are opened read-only. KB integer keys differ between the two KB builds, so rows are compared by
stable keys: the source rule instance id (or bundle key plus target table), target table id, positions and names.
Exit code 1 when anything differs beyond the tolerance.
"""
import json
import sqlite3
import sys
from collections import defaultdict

TOLERANCE = 1e-6


def connect(path):
    return sqlite3.connect("file:" + path.replace("\\", "/") + "?mode=ro", uri=True)


def table_matches(c, run_id, old):
    sql = """SELECT t.target_table_id, t.match_method, t.decision, t.best_score, t.second_best_score, t.score_margin,
                    t.candidate_shape_id, {src}
             FROM run_table_match t {join}
             WHERE t.inheritance_run_id=? ORDER BY t.target_table_ordinal, t.match_method"""
    if old:
        sql = sql.format(
            src="d.form_code, d.source_title, o.canonical_id",
            join="LEFT JOIN ref_document d ON d.build_id=t.reference_build_id AND d.document_id=t.source_document_id "
                 "LEFT JOIN ref_document_object o ON o.build_id=t.reference_build_id AND o.object_pk=t.source_table_object_pk")
    else:
        sql = sql.format(src="t.source_form_code, t.source_title, t.source_table_canonical_id", join="")
    return {(r[0], r[1]): r[2:] for r in c.execute(sql, (run_id,))}


def table_names(c, run_id):
    return {r[0]: r[1] for r in c.execute("SELECT table_match_pk, target_table_id FROM run_table_match WHERE inheritance_run_id=?", (run_id,))}


def proposals(c, run_id):
    tables = table_names(c, run_id)
    result = {}
    by_pk = {}
    q = """SELECT proposal_pk, rule_id, decision, confidence, eligibility_class, target_object_id,
                  complete_parameter_mapping, placement_method, provenance_json, table_match_pk
           FROM run_rule_proposal WHERE inheritance_run_id=? ORDER BY proposal_pk"""
    for pk, rule, decision, conf, elig, target, complete, method, prov, match_pk in c.execute(q, (run_id,)):
        p = json.loads(prov)
        if method == "DIRECT_LINEAGE":
            key = ("D", p.get("source_rule_instance"))
        else:
            key = ("B", p.get("bundleKey"), tables.get(match_pk))
        if key in result:
            key = key + (pk,)
        row = {"rule": rule, "decision": decision, "confidence": conf, "eligibility": elig, "target": target,
               "complete": complete, "method": method, "table": tables.get(match_pk),
               "params": [], "gates": [], "controls": []}
        result[key] = row
        by_pk[pk] = row
    for pk, g, pos, role, target, method, score, status, failure in c.execute(
            """SELECT proposal_pk, group_position, parameter_position, parameter_role, target_object_id, mapping_method,
                      mapping_score, status, failure_reason
               FROM run_parameter_mapping WHERE inheritance_run_id=? ORDER BY mapping_pk""", (run_id,)):
        if pk in by_pk:
            by_pk[pk]["params"].append((g, pos, role, target, method, round(score or 0, 6), status, failure))
    for pk, name, status, severity in c.execute(
            """SELECT proposal_pk, gate_name, status, severity FROM run_gate_result
               WHERE inheritance_run_id=? AND proposal_pk IS NOT NULL ORDER BY gate_result_pk""", (run_id,)):
        if pk in by_pk:
            by_pk[pk]["gates"].append((name, status, severity))
    for pk, target, ctype, status, decision in c.execute(
            """SELECT proposal_pk, target_object_id, proposed_control_type, compatibility_status, decision
               FROM run_control_proposal WHERE inheritance_run_id=? ORDER BY control_proposal_pk""", (run_id,)):
        if pk in by_pk:
            by_pk[pk]["controls"].append((target, ctype, status, decision))
    return result


def close(a, b):
    if a is None or b is None:
        return a == b
    return abs(a - b) <= TOLERANCE


def main():
    if len(sys.argv) != 5:
        print(__doc__)
        return 2
    old_db, old_run, new_db, new_run = sys.argv[1:]
    old, new = connect(old_db), connect(new_db)
    problems = defaultdict(list)

    old_t, new_t = table_matches(old, old_run, True), table_matches(new, new_run, False)
    for key in sorted(set(old_t) | set(new_t), key=str):
        if key not in old_t or key not in new_t:
            problems["table match only in one run"].append(key)
            continue
        a, b = old_t[key], new_t[key]
        same = a[0] == b[0] and all(close(a[i], b[i]) for i in (1, 2, 3)) and a[4] == b[4] and a[5:] == b[5:]
        if not same:
            problems["table match differs"].append((key, a, b))

    old_p, new_p = proposals(old, old_run), proposals(new, new_run)
    print(f"tables: old {len(old_t)}, new {len(new_t)}; proposals: old {len(old_p)}, new {len(new_p)}")
    for key in sorted(set(old_p) | set(new_p), key=str):
        if key not in old_p or key not in new_p:
            problems["proposal only in one run"].append((key, "old" if key in old_p else "new"))
            continue
        a, b = old_p[key], new_p[key]
        for field in ("rule", "decision", "eligibility", "target", "complete", "method", "table"):
            if a[field] != b[field]:
                problems[f"proposal {field} differs"].append((key, a[field], b[field]))
        if not close(a["confidence"], b["confidence"]):
            problems["proposal confidence differs"].append((key, a["confidence"], b["confidence"]))
        if a["gates"] != b["gates"]:
            problems["gates differ"].append((key, a["gates"], b["gates"]))
        if a["controls"] != b["controls"]:
            problems["controls differ"].append((key, a["controls"], b["controls"]))
        if a["params"] != b["params"]:
            problems["parameter mappings differ"].append((key, [x for x in a["params"] if x not in b["params"]][:2],
                                                          [x for x in b["params"] if x not in a["params"]][:2]))
    if not problems:
        print("IDENTICAL: table matches, proposals, parameter mappings, gates and control proposals")
        return 0
    for name, items in problems.items():
        print(f"{name}: {len(items)}")
        for item in items[:3]:
            print("   ", item)
    return 1


if __name__ == "__main__":
    sys.exit(main())
