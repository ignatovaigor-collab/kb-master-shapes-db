"""Mechanical backstop for the context rules: new or changed Java artifacts and new credentials files.

Purpose: the editor skill limits class context to 4 lines of about 120 characters; this check enforces that.
Contract: from the repository root run
`python .github/skills/kc-kb-context-editor/scripts/check_context.py [path ...]`.
Without paths it checks what git reports as new or modified. It lists violations and exits 1, else exits 0.
Verification: run it on a file with a long Javadoc and on one with a short Javadoc; see the editor skill.
"""
import re
import subprocess
import sys
from pathlib import Path

MAX_CLASS_LINES = 4
MAX_PACKAGE_LINES = 60
MAX_LINE_LENGTH = 120
SECRET_SUFFIXES = {".config", ".pem", ".key", ".pfx", ".p12", ".jks", ".keystore", ".env"}

TYPE_DECLARATION = re.compile(
    r"^(?:(?:public|protected|private|abstract|final|sealed|non-sealed|static|strictfp)\s+)*"
    r"(?:class|interface|enum|record|@interface)\s+\w+", re.M)
PACKAGE_DECLARATION = re.compile(r"^package\s+[\w.]+\s*;", re.M)
ANNOTATION_LINE = re.compile(r"@\w+(?:\([^)]*\))?\s*$")


def git(root, *args):
    result = subprocess.run(["git", "-C", str(root), *args], capture_output=True, text=True, encoding="utf-8")
    return result.returncode, result.stdout


def repository_root():
    code, out = git(Path.cwd(), "rev-parse", "--show-toplevel")
    if code != 0:
        sys.exit("Not inside a git repository")
    return Path(out.strip())


def changed_files(root):
    """Returns (path, is_new) for files that git reports as new or modified."""
    code, out = git(root, "status", "--porcelain", "-z", "--untracked-files=all")
    entries = out.split("\0")
    files, i = [], 0
    while i < len(entries):
        entry = entries[i]
        i += 1
        if len(entry) < 4:
            continue
        status, name = entry[:2], entry[3:]
        if status[0] in "RC":
            i += 1
        if "D" in status:
            continue
        files.append((root / name, status in ("??", "A ") or "A" in status))
    return files


def class_javadoc(text, package_info):
    """Returns the raw lines of the Javadoc before the first top-level type (or package), or None."""
    match = (PACKAGE_DECLARATION if package_info else TYPE_DECLARATION).search(text)
    if not match:
        return None
    head = text[:match.start()].rstrip()
    while True:
        last = head.rsplit("\n", 1)[-1].strip()
        if ANNOTATION_LINE.fullmatch(last) and "*/" not in last:
            head = head[:head.rfind(last)].rstrip()
        else:
            break
    if not head.endswith("*/"):
        return None
    start = head.rfind("/**")
    if start < 0 or "*/" in head[start:-2]:
        return None
    return head[start:].splitlines()


def content_lines(raw):
    lines = []
    for line in raw:
        line = line.strip()
        line = line.removeprefix("/**").removesuffix("*/").strip().lstrip("*").strip()
        if line:
            lines.append(line)
    return lines


def check_java(path, text, name):
    package_info = path.name == "package-info.java"
    raw = class_javadoc(text, package_info)
    if raw is None:
        return [f"{name}: no {'package' if package_info else 'class-level'} Javadoc"]
    problems = []
    limit = MAX_PACKAGE_LINES if package_info else MAX_CLASS_LINES
    count = len(content_lines(raw))
    if count > limit:
        problems.append(f"{name}: Javadoc has {count} content lines, the limit is {limit}; "
                        "move detail to the module or package note")
    if not package_info:
        long_lines = [line for line in raw if len(line.rstrip()) > MAX_LINE_LENGTH]
        if long_lines:
            problems.append(f"{name}: {len(long_lines)} Javadoc line(s) longer than {MAX_LINE_LENGTH} characters")
    return problems


def is_secret_file(path):
    return path.suffix.lower() in SECRET_SUFFIXES or path.name.startswith(".env")


def main(argv):
    root = repository_root()
    explicit = [(Path(arg).resolve(), None) for arg in argv]
    candidates = explicit or changed_files(root)
    problems = []
    for path, is_new in candidates:
        if not path.is_file():
            continue
        try:
            name = path.relative_to(root).as_posix()
        except ValueError:
            name = str(path)
        if is_secret_file(path) and is_new:
            problems.append(f"{name}: looks like a credentials file and git does not ignore it; add an ignore entry")
        if path.suffix != ".java" or "/src/test/" in name:
            continue
        text = path.read_text(encoding="utf-8")
        if is_new is False:
            code, old = git(root, "show", f"HEAD:{name}")
            old_raw = class_javadoc(old, path.name == "package-info.java") if code == 0 else None
            new_raw = class_javadoc(text, path.name == "package-info.java")
            if code == 0 and old_raw == new_raw:
                continue
        problems.extend(check_java(path, text, name))
    if problems:
        print("Context check FAILED:")
        for problem in problems:
            print("  " + problem)
        return 1
    print("Context check OK")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
