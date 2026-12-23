#!/usr/bin/env python3
"""Compare rainbow-environment-plan's public header with its checked-in API spec.

Usage: check-api.py HEADER SPEC        exit 1 and print a diff when they differ
       check-api.py HEADER --write SPEC  rewrite the spec from the header

The spec is the header's public declarations, one statement per line, without comments or private members.
Any change to it is an API change: anything using the library compares against it before changing.
"""
import difflib
import re
import sys

HEADER_LINE = "# rainbow-environment-plan public API (generated from src/RainbowEnvironmentPlan.h by tools/check-api.py)"


def statements(text):
    text = re.sub(r"//[^\n]*", "", text)
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    lines = [l for l in text.splitlines() if not l.strip().startswith("#")]
    # Inline bodies are implementation, not API: keep the declaration only.
    text = re.sub(r"\)(\s*const)?\s*\{[^{}]*\}", lambda m: ")" + (m.group(1) or "") + ";", "\n".join(lines))
    lines = text.splitlines()
    out, depth_private, stack = [], None, []
    buf = ""
    for ch in " ".join(lines):
        buf += ch
        if ch in "{};":
            stmt = " ".join(buf.split())
            buf = ""
            if stmt in ("", ";"):
                continue
            # Track class bodies so private sections can be dropped.
            if stmt.endswith("{"):
                stack.append(stmt)
            closing = stmt == "}" or stmt.startswith("}")
            label = re.match(r"^(public|private|protected):\s*(.*)$", stmt)
            if label:
                depth_private = len(stack) if label.group(1) != "public" else None
                stmt = label.group(2)
                if not stmt:
                    continue
                if stmt.endswith("{"):
                    stack.append(stmt)
            if depth_private is not None and len(stack) >= depth_private and not (closing and len(stack) == depth_private):
                if stmt.endswith("{") and stack and stack[-1] == stmt and len(stack) > depth_private:
                    pass
                if closing and stack:
                    stack.pop()
                continue
            if closing:
                if stack:
                    stack.pop()
                if depth_private is not None and len(stack) < depth_private:
                    depth_private = None
            out.append(stmt)
    return out


def main():
    args = sys.argv[1:]
    header = open(args[0], encoding="utf-8").read()
    spec_text = "\n".join([HEADER_LINE] + statements(header)) + "\n"
    if len(args) == 3 and args[1] == "--write":
        open(args[2], "w", encoding="utf-8").write(spec_text)
        return 0
    current = open(args[1], encoding="utf-8").read()
    if current == spec_text:
        return 0
    sys.stdout.writelines(difflib.unified_diff(current.splitlines(True), spec_text.splitlines(True), "checked-in spec", "header"))
    print("\nThe public API changed. If that is intended, run: tools/check-api.py src/RainbowEnvironmentPlan.h --write api/rainbow-environment-plan.public-api.txt")
    return 1


if __name__ == "__main__":
    sys.exit(main())
