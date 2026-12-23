#!/usr/bin/env python3
"""Validate a rainbow-environment-plan contract directory against contract/schema/contract.schema.json.

Usage: check-contract.py CONTRACT_DIR
Exits 77 (skipped) when Python's jsonschema module is not installed.
"""
import json
import os
import sys

try:
    import jsonschema
except ImportError:
    print("jsonschema is not installed; skipping the schema check")
    sys.exit(77)


def main():
    root = sys.argv[1]
    schema = json.load(open(os.path.join(root, "schema", "contract.schema.json"), encoding="utf-8"))
    defs = schema["$defs"]
    contract = json.load(open(os.path.join(root, "contract.json"), encoding="utf-8"))
    checks = [("contract", "contract.json", contract)]
    for kind, name in contract["files"].items():
        checks.append((kind, name, json.load(open(os.path.join(root, name), encoding="utf-8"))))
    for name in sorted(os.listdir(os.path.join(root, "vectors"))):
        if name.endswith(".json"):
            checks.append(("vectors", "vectors/" + name, json.load(open(os.path.join(root, "vectors", name), encoding="utf-8"))))
    failed = 0
    for kind, name, data in checks:
        validator = jsonschema.Draft202012Validator({"$ref": "#/$defs/" + kind, "$defs": defs})
        for error in sorted(validator.iter_errors(data), key=lambda e: list(e.path)):
            failed += 1
            print("%s: %s: %s" % (name, "/".join(str(p) for p in error.path), error.message))
    print("%d files checked, %d problems" % (len(checks), failed))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
