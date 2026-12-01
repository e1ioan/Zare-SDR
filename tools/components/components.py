#!/usr/bin/env python3
"""Optional source components: list them, check their markers, or remove them from a tree.

A component is declared by tools/components/<id>.json and owns:
  * paths: files or directories (glob patterns allowed) that belong only to it;
  * marker lines in shared files, in any comment syntax:
      component:<id>:begin ... component:<id>:end   lines removed with the component
      component:<id>:line                           this single line is removed
      component:<id>:else-begin ... component:<id>:else-end
                                                    kept, uncommented, only when it is removed
    An else block sits inside a comment in the full source, for example
      <!-- component:<id>:else-begin
      replacement text
      component:<id>:else-end -->
    so the full source is unaffected and the reduced source gets the replacement.
  * drop_empty_sections: Markdown files whose "## " sections become empty and are removed;
  * regenerate: Python scripts (relative to the root) rerun after removal, for generated files;
  * traces: regular expressions (case-insensitive) that must not match anywhere afterwards.

Removal is deterministic, so the same commit always reduces to the same tree. It fails
rather than leave a partial or inconsistent tree.
"""
import argparse
import json
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
DEFINITIONS = PurePosixPath("tools/components")
ID = re.compile(r"[a-z0-9][a-z0-9-]{0,39}")
MARKER = re.compile(r"component:([a-z0-9][a-z0-9-]{0,39}):(else-begin|else-end|begin|end|line)(?![\w-])")
SKIP_DIRS = {".git", "build", ".gradle", ".cxx", ".kotlin", ".idea", "__pycache__", ".zare-dev",
             "releases", "validation", "signing", "handoff"}


class ComponentError(ValueError):
    pass


def definitions(root):
    folder = root / DEFINITIONS
    found = {}
    for file in sorted(folder.glob("*.json")) if folder.is_dir() else ():
        data = json.loads(file.read_text(encoding="utf-8"))
        found[file.stem] = validate(file, data)
    return found


def relative(value, label):
    path = PurePosixPath(value) if isinstance(value, str) else None
    if not path or not value or path.is_absolute() or ".." in path.parts or "\\" in value:
        raise ComponentError(f"{label}: invalid relative path {value!r}")
    return value


def validate(file, data):
    if not isinstance(data, dict) or data.get("id") != file.stem or not ID.fullmatch(file.stem):
        raise ComponentError(f"{file.name}: id must match the file name ({ID.pattern})")
    for key in ("name", "description"):
        if not isinstance(data.get(key), str) or not data[key].strip():
            raise ComponentError(f"{file.name}: missing {key}")
    lists = {key: data.get(key, []) for key in ("paths", "drop_empty_sections", "regenerate", "traces")}
    if not all(isinstance(v, list) for v in lists.values()):
        raise ComponentError(f"{file.name}: paths, drop_empty_sections, regenerate and traces are lists")
    for value in lists["paths"] + lists["drop_empty_sections"]:
        relative(value, file.name)
    for command in lists["regenerate"]:
        if not isinstance(command, list) or not command or not all(isinstance(a, str) for a in command):
            raise ComponentError(f"{file.name}: regenerate entries are [script, args...]")
        relative(command[0], file.name)
    for pattern in lists["traces"]:
        re.compile(pattern)
    return {**data, **lists}


def text_files(root):
    stack = [root]
    while stack:
        folder = stack.pop()
        for entry in sorted(folder.iterdir()):
            if entry.is_symlink():
                continue
            if entry.is_dir():
                if entry.name not in SKIP_DIRS:
                    stack.append(entry)
                continue
            data = entry.read_bytes()
            if b"\0" in data[:8192]:
                continue
            try:
                yield entry, data.decode("utf-8")
            except UnicodeDecodeError:
                continue


def strip_markers(text, ids, name):
    """Return text with the markers of ``ids`` applied, or None when nothing changed."""
    if not any(f"component:{i}:" in text for i in ids):
        return None
    state = {}
    out = []
    removed = False
    for number, line in enumerate(text.splitlines(keepends=True), 1):
        found = [m for m in MARKER.finditer(line) if m.group(1) in ids]
        if len(found) > 1:
            raise ComponentError(f"{name}:{number}: one marker per line")
        if found:
            removed = True
            cid, kind = found[0].groups()
            current = state.get(cid)
            expected = {"begin": None, "line": None, "else-begin": None, "end": "drop", "else-end": "else"}[kind]
            if current != expected:
                raise ComponentError(f"{name}:{number}: unbalanced component:{cid}:{kind}")
            state[cid] = {"begin": "drop", "else-begin": "else"}.get(kind)
            continue
        if "drop" in state.values():
            removed = True
            continue
        # Removing a paragraph between two blank lines must not leave a double blank line.
        if removed and not line.strip() and out and not out[-1].strip():
            removed = False
            continue
        out.append(line)
        removed = False
    open_blocks = [cid for cid, value in state.items() if value]
    if open_blocks:
        raise ComponentError(f"{name}: unclosed block for {', '.join(open_blocks)}")
    return "".join(out)


def drop_empty_sections(text):
    lines = text.splitlines(keepends=True)
    out = []
    index = 0
    while index < len(lines):
        line = lines[index]
        if line.startswith("## "):
            end = index + 1
            while end < len(lines) and not lines[end].startswith("#"):
                end += 1
            if all(not row.strip() for row in lines[index + 1:end]):
                index = end
                continue
        out.append(line)
        index += 1
    return "".join(out)


def matches(root, pattern):
    found = sorted(root.glob(pattern))
    if not found:
        raise ComponentError(f"Component path no longer exists: {pattern}")
    return found


def check(root, ids=None):
    found = definitions(root)
    ids = list(found) if ids is None else ids
    for cid in ids:
        if cid not in found:
            raise ComponentError(f"Unknown component: {cid}")
        for pattern in found[cid]["paths"]:
            matches(root, pattern)
    for file, text in text_files(root):
        strip_markers(text, set(found), file.relative_to(root).as_posix())
    return found


def remove(root, ids):
    root = root.resolve()
    found = check(root, ids)
    chosen = {cid: found[cid] for cid in ids}
    for file, text in list(text_files(root)):
        changed = strip_markers(text, set(chosen), file.relative_to(root).as_posix())
        if changed is not None:
            file.write_text(changed, encoding="utf-8", newline="")
    for spec in chosen.values():
        for pattern in spec["paths"]:
            for path in matches(root, pattern):
                shutil.rmtree(path) if path.is_dir() else path.unlink()
        for name in spec["drop_empty_sections"]:
            file = root / name
            file.write_text(drop_empty_sections(file.read_text(encoding="utf-8")), encoding="utf-8", newline="")
    for cid in chosen:
        (root / DEFINITIONS / f"{cid}.json").unlink()
    for command in [c for spec in chosen.values() for c in spec["regenerate"]]:
        subprocess.run([sys.executable, "-I", "-B", str(root / command[0]), *command[1:]], cwd=root, check=True)
    patterns = [re.compile(p, re.IGNORECASE) for spec in chosen.values() for p in spec["traces"]]
    patterns += [re.compile(re.escape(f"component:{cid}:")) for cid in chosen]
    hits = []
    for file, text in text_files(root):
        for number, line in enumerate(text.splitlines(), 1):
            if any(p.search(line) for p in patterns):
                hits.append(f"{file.relative_to(root).as_posix()}:{number}: {line.strip()[:120]}")
    for file in root.rglob("*"):
        name = file.relative_to(root).as_posix()
        if not set(file.relative_to(root).parts) & SKIP_DIRS and any(p.search(name) for p in patterns):
            hits.append(f"{name}: path still present")
    if hits:
        raise ComponentError("Removed component still referenced:\n  " + "\n  ".join(hits[:30]))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--root", type=Path, default=ROOT)
    sub = parser.add_subparsers(dest="action", required=True)
    sub.add_parser("list", help="print the optional components as JSON")
    sub.add_parser("check", help="validate definitions, paths and markers")
    rm = sub.add_parser("remove", help="remove components from the tree in place")
    rm.add_argument("ids", nargs="+")
    args = parser.parse_args()
    root = args.root.resolve()
    try:
        if args.action == "list":
            found = definitions(root)
            print(json.dumps([{k: found[c][k] for k in ("id", "name", "description")} for c in found], indent=2))
        elif args.action == "check":
            print(f"Components OK: {', '.join(check(root)) or 'none'}")
        else:
            ids = list(dict.fromkeys(args.ids))
            if not all(ID.fullmatch(i) for i in ids):
                raise ComponentError("Invalid component id")
            remove(root, ids)
            print(f"Removed components: {', '.join(ids)}")
    except (ComponentError, ValueError, OSError, subprocess.CalledProcessError) as error:
        print(f"components: {error}", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
