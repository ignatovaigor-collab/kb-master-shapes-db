"""Runs the packet builder for every matcher run of the parity database and compares the packets with a Studio job.

Usage: python run_packet_parity.py RULE_CARDS_FILE [STUDIO_JOB_ID]   (default job fj-1ed253ef-a67, the Studio's whole-package job)
RULE_CARDS_FILE is a generated rule_cards.md, for example one of a Studio instructions snapshot; judge requires it.
Needs: KB_Rules_Work/parity/runs_new.db with the runs parity-<CODE> (from run_match_parity.py) and the shaded jar.
Writes the packets to KB_Rules_Work/parity/packets_new/<run id>/ and prints one line per document.
No model is called. Exit code 1 when any document differs.
"""
import sqlite3
import subprocess
import sys
from pathlib import Path

MODULE = Path(__file__).resolve().parents[2]
PARITY = MODULE / "KB_Rules_Work" / "parity"
CORPUS = MODULE.parents[1] / "INHERITANCE_CORPUS"
STUDIO_DB = CORPUS / "studio_runtime" / "final_judgement.db"
NEW_KB = MODULE.parent / "KB_Master_Shapes_Creator" / "KB_Work" / "kc_reference.db"
JAR = MODULE / "KB_Rules_Assigner_App" / "target" / "kb-rules-assigner.jar"


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    cards = sys.argv[1]
    job = sys.argv[2] if len(sys.argv) > 2 else "fj-1ed253ef-a67"
    studio = sqlite3.connect("file:" + str(STUDIO_DB).replace("\\", "/") + "?mode=ro", uri=True)
    runs = sqlite3.connect("file:" + str(PARITY / "runs_new.db").replace("\\", "/") + "?mode=ro", uri=True)
    in_job = {r[0] for r in studio.execute("SELECT document_code FROM judgement_document WHERE job_id=?", (job,))}
    failures = 0
    for run_id, code in runs.execute(
            "SELECT i.inheritance_run_id, d.document_code FROM run_inheritance i JOIN run_document d ON d.inheritance_run_id=i.inheritance_run_id "
            "WHERE d.status='SUCCEEDED' ORDER BY d.document_code"):
        if code not in in_job:
            print(f"SKIP {code:9} not in Studio job {job}")
            continue
        build = subprocess.run(
            ["java", "-jar", str(JAR), "judge", "--kb-db", str(NEW_KB), "--run-db", str(PARITY / "runs_new.db"), "--run-id", run_id, "--rule-cards", cards,
             "--target", str(CORPUS / "studio_runtime" / "targets" / f"{code}_enriched.json"), "--packets-only",
             "--out-dir", str(PARITY / "packets_new")], capture_output=True, text=True, cwd=MODULE)
        if build.returncode != 0:
            print(f"FAIL {code:9} judge exit {build.returncode}: {build.stdout[-300:]} {build.stderr[-300:]}")
            failures += 1
            continue
        compare = subprocess.run(
            [sys.executable, str(Path(__file__).with_name("compare_packets.py")), str(STUDIO_DB), job, code,
             str(PARITY / "packets_new" / run_id)], capture_output=True, text=True)
        failures += compare.returncode != 0
        print(("OK   " if compare.returncode == 0 else "DIFF ") + f"{code:9} " + compare.stdout.strip().replace("\n", "\n     "))
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
