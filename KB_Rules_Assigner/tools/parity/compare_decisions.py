"""Compares the decisions of two judgement jobs for one document (a Studio job and a new job), item by item.

Usage: python compare_decisions.py STUDIO_DB STUDIO_JOB CODE NEW_DB NEW_JOB
Both databases are opened read-only. The model is not deterministic, so this reports agreement, not identity:
same verdict, same confidence, and same placements (key, table, row, cell). Exit code 0 always; read the numbers.
"""
import json
import sqlite3
import sys


def load(db, job, code):
    conn = sqlite3.connect("file:" + db.replace("\\", "/") + "?mode=ro", uri=True)
    rows = conn.execute(
        """SELECT item_id, usable, decision_json FROM judgement_decision
           WHERE job_id=? AND document_code=? AND attempt=(SELECT MAX(attempt) FROM judgement_document WHERE job_id=? AND document_code=?)""",
        (job, code, job, code)).fetchall()
    out = {}
    for item_id, usable, text in rows:
        d = json.loads(text)
        places = sorted((p["key"], p["T"], p.get("R"), p.get("C")) for p in d.get("placements", []))
        out[item_id] = {"usable": usable, "verdict": d["verdict"], "confidence": d["confidence"], "places": places}
    return out


def main():
    if len(sys.argv) != 6:
        print(__doc__)
        return 2
    a = load(*sys.argv[1:4])
    b = load(sys.argv[4], sys.argv[5], sys.argv[3])
    both = sorted(set(a) & set(b))
    same_verdict = sum(a[i]["verdict"] == b[i]["verdict"] for i in both)
    same_conf = sum(a[i]["confidence"] == b[i]["confidence"] for i in both)
    same_places = sum(a[i]["places"] == b[i]["places"] for i in both)
    print(f"items: Studio {len(a)}, new {len(b)}, in both {len(both)}")
    print(f"same verdict {same_verdict}, same confidence {same_conf}, same placements {same_places}")
    for i in both:
        if a[i]["places"] != b[i]["places"] or a[i]["verdict"] != b[i]["verdict"]:
            print(f"  {i}: Studio {a[i]['verdict']} {a[i]['places']} | new {b[i]['verdict']} {b[i]['places']}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
