"""Compare two MASTER_SHAPES export folders file by file (read-only).

Usage: python compare_exports.py OLD_DIR NEW_DIR [--ignore key1,key2,...]
Keys listed in --ignore are removed everywhere before the JSON documents are compared.
buildId, generatedAt and legacyPath (an absolute path of the machine that ran the build) are always ignored.
"""
import argparse
import json
import sys
from pathlib import Path

DEFAULT_IGNORE = {"generatedAt", "buildId", "legacyPath"}


def strip(node, ignore):
    if isinstance(node, dict):
        return {k: strip(v, ignore) for k, v in node.items() if k not in ignore}
    if isinstance(node, list):
        return [strip(v, ignore) for v in node]
    return node


def files(root):
    return {p.relative_to(root).as_posix(): p for p in root.rglob("*") if p.is_file()}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("old_dir")
    parser.add_argument("new_dir")
    parser.add_argument("--ignore", default="")
    args = parser.parse_args()
    ignore = DEFAULT_IGNORE | {k for k in args.ignore.split(",") if k}

    old, new = files(Path(args.old_dir)), files(Path(args.new_dir))
    only_old = sorted(set(old) - set(new))
    only_new = sorted(set(new) - set(old))
    same = different = 0
    different_files = []
    for name in sorted(set(old) & set(new)):
        a = json.loads(old[name].read_text(encoding="utf-8"))
        b = json.loads(new[name].read_text(encoding="utf-8"))
        if strip(a, ignore) == strip(b, ignore):
            same += 1
        else:
            different += 1
            different_files.append(name)
    print(f"files: old={len(old)} new={len(new)} common={same + different}")
    print(f"identical after ignoring {sorted(ignore)}: {same}")
    print(f"only in old: {only_old}")
    print(f"only in new: {only_new}")
    print(f"different: {different_files}")
    sys.exit(0 if not (only_old or only_new or different_files) else 1)


if __name__ == "__main__":
    main()
