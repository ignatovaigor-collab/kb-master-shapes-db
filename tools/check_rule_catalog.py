"""Checks that the workspace holds one rule catalog and no other copy of it.

The shared catalog is KB_Rules_Assigner/KB_Config/catalogs/Rule_Catalog.json. The processor, the shapes creator and
the Studio read it from there. Any other Rule_Catalog.json under the repository is a copy that can drift, and
Expanded_Rule_Catalog.json is an old file that no tool reads any more (reported, not a failure).

Usage: python tools/check_rule_catalog.py [repository root]
Exit code: 0 when the shared file exists and no other copy differs from it, 1 otherwise.
Skips target, KB_Work*, KB_OutputResults, KB_InputPackages and KB_Rules_Work folders (generated or proprietary data).
"""
import hashlib
import json
import sys
from pathlib import Path

SHARED = Path("KB_Rules_Assigner/KB_Config/catalogs/Rule_Catalog.json")
SKIPPED_DIRS = {".git", "target", "node_modules", "KB_OutputResults", "KB_InputPackages", "KB_Rules_Work", "__pycache__"}


def describe(file):
    data = file.read_bytes()
    rules = len(json.loads(data.decode("utf-8-sig")).get("rules", []))
    return hashlib.sha256(data).hexdigest(), rules


def find_copies(root):
    for path in sorted(root.rglob("Rule_Catalog.json")):
        parts = path.relative_to(root).parts[:-1]
        if any(part in SKIPPED_DIRS or part.startswith("KB_Work") for part in parts):
            continue
        yield path


def check(root):
    """Returns (ok, lines) for the catalogs under root."""
    shared = root / SHARED
    if not shared.is_file():
        return False, [f"MISSING {SHARED.as_posix()}: the shared rule catalog is not there"]
    digest, rules = describe(shared)
    lines = [f"SHARED {SHARED.as_posix()} ({rules} rules, sha256 {digest[:12]})"]
    ok = True
    for copy in find_copies(root):
        if copy == shared:
            continue
        other, count = describe(copy)
        relative = copy.relative_to(root).as_posix()
        if other == digest:
            lines.append(f"COPY   {relative} (identical; delete it, nothing should read it)")
        else:
            ok = False
            lines.append(f"DIFF   {relative} ({count} rules, sha256 {other[:12]}); it is not the shared catalog")
    for old in sorted(root.rglob("Expanded_Rule_Catalog.json")):
        parts = old.relative_to(root).parts[:-1]
        if not any(part in SKIPPED_DIRS or part.startswith("KB_Work") for part in parts):
            lines.append(f"OLD    {old.relative_to(root).as_posix()} (no tool reads it any more; delete it)")
    return ok, lines


def main(argv):
    root = Path(argv[1]).resolve() if len(argv) > 1 else Path(__file__).resolve().parents[1]
    ok, lines = check(root)
    print("\n".join(lines))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
