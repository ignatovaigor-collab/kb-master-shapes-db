"""Compares the extension candidates of the new generator with the experiment's candidate files.

Usage: python compare_extension_candidates.py NEW_JSON EXPERIMENT_EXT_DIR
NEW_JSON comes from ExtensionCandidatesDump.java; the directory holds the experiment's candidates_<code>.json.
Candidates are compared as sets of (rule id, table, row, cells); candidate ids may differ because the order of the
decisions differs. Exit code 1 when any document differs.
"""
import json
import sys
from pathlib import Path


def key(rule, t, r, cells):
    return (rule, t, r, tuple(sorted((c["role"], c["C"]) for c in cells)))


def main():
    new = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
    ext_dir = Path(sys.argv[2])
    differences = 0
    total_old = total_new = 0
    for f in sorted(ext_dir.glob("candidates_*.json")):
        code = f.stem.replace("candidates_", "")
        old = {key(c["ruleId"], c["T"], c["R"], c["cells"]) for c in json.loads(f.read_text(encoding="utf-8"))["candidates"]}
        mine = {key(c["ruleId"], c["T"], c["R"], c["cells"]) for c in new.get(code, [])}
        total_old += len(old)
        total_new += len(mine)
        status = "OK  " if old == mine else "DIFF"
        differences += old != mine
        print(f"{status} {code:9} experiment {len(old):3}  new {len(mine):3}" + ("" if old == mine else
              f"  only experiment {len(old - mine)}, only new {len(mine - old)}"))
    print(f"TOTAL experiment {total_old}, new {total_new}, documents that differ {differences}")
    return 1 if differences else 0


if __name__ == "__main__":
    sys.exit(main())
