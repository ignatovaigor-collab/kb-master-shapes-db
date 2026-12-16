"""Parity check: compares the new parent selector with the Studio's stored ranking, target by target.

Input:  KB_Rules_Work/parity/old/studio_candidates.json (from tools/parity/StudioParentDump.java)
        KB_Rules_Work/parity/new/<CODE>.parent-decision.json (from the select-parent command)
Output: a table on stdout; exit code 1 when any target differs beyond the tolerance.
Document ids differ between the two KB builds, so candidates are compared by form code, title and score.
"""
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2] / "KB_Rules_Work" / "parity"
TOLERANCE = 0.0001


def key(candidate):
    return (candidate["formCode"], candidate["title"])


def main():
    old = json.loads((ROOT / "old" / "studio_candidates.json").read_text(encoding="utf-8"))
    differences = 0
    for code, old_list in old.items():
        new_file = ROOT / "new" / f"{code}.parent-decision.json"
        new_list = json.loads(new_file.read_text(encoding="utf-8"))["candidates"]
        problems = []
        if len(old_list) != len(new_list):
            problems.append(f"candidate count {len(old_list)} vs {len(new_list)}")
        for index, (a, b) in enumerate(zip(old_list, new_list), start=1):
            if key(a) != key(b):
                problems.append(f"rank {index}: {key(a)} vs {key(b)}")
            elif a["relationship"] != b["relationship"]:
                problems.append(f"rank {index} {key(a)}: relationship {a['relationship']} vs {b['relationship']}")
            elif abs(a["score"] - b["score"]) > TOLERANCE or abs(a["structuralScore"] - b["structuralScore"]) > TOLERANCE:
                problems.append(f"rank {index} {key(a)}: score {a['score']}/{a['structuralScore']} vs "
                                f"{b['score']}/{b['structuralScore']}")
        status = "OK  " if not problems else "DIFF"
        differences += bool(problems)
        print(f"{status} {code:9} top1 {old_list[0]['formCode']:9} {old_list[0]['score']:.4f} | "
              f"{new_list[0]['formCode']:9} {new_list[0]['score']:.4f}")
        for problem in problems:
            print(f"       {problem}")
    print(f"{len(old) - differences} of {len(old)} targets identical")
    return 1 if differences else 0


if __name__ == "__main__":
    sys.exit(main())
