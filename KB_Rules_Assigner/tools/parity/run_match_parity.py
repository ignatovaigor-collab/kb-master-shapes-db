"""Runs the matcher for every prepared target that has a stored Studio run and compares the two runs.

Usage: python run_match_parity.py
Needs: KB_Rules_Work/parity/new/<CODE>.parent-decision.json (from select-parent), the shaded jar, JAVA_HOME or java on PATH.
For each target the newest SUCCEEDED Studio run on studio_runtime/targets/<CODE>_enriched.json whose parent form code and
title equal the new decision's parent is the reference; targets without such a run are listed as skipped.
Output: KB_Rules_Work/parity/runs_new.db (one run per target) and one line per target; exit code 1 when any differs.
"""
import json
import os
import sqlite3
import subprocess
import sys
from pathlib import Path

MODULE = Path(__file__).resolve().parents[2]
WORK = MODULE / "KB_Rules_Work" / "parity"
OLD_DB = MODULE.parents[1] / "INHERITANCE_CORPUS" / "kc_inheritance.db"
NEW_KB = MODULE.parent / "KB_Master_Shapes_Creator" / "KB_Work" / "kc_reference.db"
TARGETS = MODULE.parents[1] / "INHERITANCE_CORPUS" / "studio_runtime" / "targets"
JAR = MODULE / "KB_Rules_Assigner_App" / "target" / "kb-rules-assigner.jar"


def old_reference(conn, code, parent_form, parent_title):
    marker = f"studio_runtime\\targets\\{code}_enriched.json"
    rows = conn.execute(
        """SELECT inheritance_run_id, configuration_json, started_at, reference_build_id FROM run_inheritance
           WHERE status='SUCCEEDED' AND target_root_path LIKE ? ORDER BY started_at DESC""",
        ("%" + marker + "%",)).fetchall()
    for run_id, configuration, _, build in rows:
        parent_id = json.loads(configuration).get("parentDocumentId")
        if parent_id is None:
            continue
        doc = conn.execute("SELECT form_code, source_title FROM ref_document WHERE build_id=? AND document_id=?",
                           (build, parent_id)).fetchone()
        if doc == (parent_form, parent_title):
            return run_id
    return None


def main():
    conn = sqlite3.connect("file:" + str(OLD_DB).replace("\\", "/") + "?mode=ro", uri=True)
    runs_db = WORK / "runs_new.db"
    failures = 0
    for decision_file in sorted((WORK / "new").glob("*.parent-decision.json")):
        decision = json.loads(decision_file.read_text(encoding="utf-8"))
        code = decision["targetCode"]
        reference = old_reference(conn, code, decision["parentFormCode"], decision["parentTitle"])
        if reference is None:
            print(f"SKIP {code:9} no stored Studio run with parent {decision['parentFormCode']} ({decision['parentTitle']})")
            continue
        run_id = f"parity-{code}"
        match = subprocess.run(
            ["java", "-jar", str(JAR), "match-rules", "--kb-db", str(NEW_KB), "--target",
             str(TARGETS / f"{code}_enriched.json"), "--parent-decision", str(decision_file), "--run-db", str(runs_db),
             "--run-id", run_id], capture_output=True, text=True)
        if match.returncode != 0:
            print(f"FAIL {code:9} match-rules exit {match.returncode}: {match.stdout[-300:]} {match.stderr[-300:]}")
            failures += 1
            continue
        compare = subprocess.run(
            [sys.executable, str(Path(__file__).with_name("compare_match_runs.py")), str(OLD_DB), reference,
             str(runs_db), run_id], capture_output=True, text=True)
        status = "OK  " if compare.returncode == 0 else "DIFF"
        failures += compare.returncode != 0
        print(f"{status} {code:9} reference {reference}")
        if compare.returncode != 0:
            print("\n".join("     " + line for line in compare.stdout.splitlines()[:12]))
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
