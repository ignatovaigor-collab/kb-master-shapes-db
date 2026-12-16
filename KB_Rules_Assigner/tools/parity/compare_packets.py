"""Parity check for the packet builder: compares the packets of a matcher run with the packets stored by a Studio job.

Usage: python compare_packets.py [--ignore-rule-definitions] STUDIO_JUDGEMENT_DB JOB_ID DOCUMENT_CODE NEW_PACKETS_DIR
The Studio store is opened read-only. Chunks are compared by name; items are compared by item id across all chunks,
so a Studio chunk that was split during the run still counts. Differences are reported by the path of the first
differing value. Exit code 1 when anything differs. Packets stored before the card clean-up (prompt kz-2) carry the old
card text and labels, so compare them with --ignore-rule-definitions. Packets from before kz-3 also differ for every
parameter the engine kept as an external reference (kbAt null, kbSourceForm added), whatever its role.
"""
import json
import sqlite3
import sys
from pathlib import Path


def first_difference(a, b, path="$"):
    if type(a) != type(b):
        return f"{path}: {type(a).__name__} vs {type(b).__name__} ({str(a)[:80]!r} vs {str(b)[:80]!r})"
    if isinstance(a, dict):
        for key in sorted(set(a) | set(b)):
            if key not in a or key not in b:
                return f"{path}.{key}: only in {'old' if key in a else 'new'}"
            found = first_difference(a[key], b[key], f"{path}.{key}")
            if found:
                return found
        return None
    if isinstance(a, list):
        if len(a) != len(b):
            return f"{path}: length {len(a)} vs {len(b)}"
        for i, (x, y) in enumerate(zip(a, b)):
            found = first_difference(x, y, f"{path}[{i}]")
            if found:
                return found
        return None
    return None if a == b else f"{path}: {str(a)[:100]!r} vs {str(b)[:100]!r}"


def main():
    ignore = "--ignore-rule-definitions" in sys.argv
    sys.argv = [a for a in sys.argv if a != "--ignore-rule-definitions"]
    if len(sys.argv) != 5:
        print(__doc__)
        return 2
    db, job, code, directory = sys.argv[1:]
    conn = sqlite3.connect("file:" + db.replace("\\", "/") + "?mode=ro", uri=True)
    old = {}
    for name, status, packet in conn.execute(
            """SELECT chunk_name, status, packet_json FROM judgement_chunk
               WHERE job_id=? AND document_code=? AND attempt=(SELECT MAX(attempt) FROM judgement_document WHERE job_id=? AND document_code=?)""",
            (job, code, job, code)):
        old[name] = (status, json.loads(packet))
    new = {p.stem: json.loads(p.read_text(encoding="utf-8")) for p in Path(directory).glob("*.json")}
    if ignore:
        for packet in [p for _, p in old.values()] + list(new.values()):
            packet.pop("ruleDefinitions", None)

    problems = []
    for name in sorted(set(old) | set(new)):
        if name not in new:
            if not (old[name][0] == "SPLIT" or name[-1] in "ab" and not name.endswith("chunk")):
                problems.append(f"chunk {name} only in the Studio job ({old[name][0]})")
            continue
        if name not in old:
            problems.append(f"chunk {name} only in the new packets")
            continue
        found = first_difference(old[name][1], new[name])
        if found:
            problems.append(f"chunk {name}: {found}")

    old_items = {i["itemId"]: i for _, p in old.values() for i in p["items"]}
    new_items = {i["itemId"]: i for p in new.values() for i in p["items"]}
    item_problems = [k for k in sorted(set(old_items) | set(new_items))
                     if k not in old_items or k not in new_items or first_difference(old_items[k], new_items[k])]
    print(f"chunks: Studio {len(old)}, new {len(new)}; items: Studio {len(old_items)}, new {len(new_items)}")
    if not problems and not item_problems:
        print("IDENTICAL packets and items")
        return 0
    for p in problems[:15]:
        print("  " + p)
    print(f"items that differ: {len(item_problems)}")
    for k in item_problems[:5]:
        print("  " + k + ": " + str(first_difference(old_items.get(k), new_items.get(k))))
    return 1


if __name__ == "__main__":
    sys.exit(main())
