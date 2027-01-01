#!/usr/bin/env python3
"""Check that host-stack metadata names real probes and contains safe package hints."""
import json
import re
from pathlib import Path

root = Path(__file__).resolve().parents[2]
rows = json.loads((Path(__file__).with_name("requirements.json")).read_text())
engine = (root / "engine-contract/src/main/kotlin/dev/droidtop/shared/containers/engine/HostCapabilities.kt").read_text()
enum = engine.split("enum class HostCapability {", 1)[1].split("}", 1)[0]
enum = re.sub(r"/\*.*?\*/", "", enum, flags=re.S)
known = set(re.findall(r"^\s*([A-Z][A-Z0-9_]*),", enum, re.M))
tools = [line.strip() for line in Path(__file__).with_name("host-tools.txt").read_text().splitlines()]
tools = [line for line in tools if line and not line.startswith("#")]
assert all(re.fullmatch(r"[A-Z][A-Z0-9_]*", line) for line in tools), tools
known.update(tools)
providers = {"PODMAN", "DISTROBOX", "LIBVIRT_CONNECTION"}
tags = {"base", "desktop", "files", "system-files", "system-readonly", "host-network",
        "windows", "seed", "distrobox", "audio", "gpu", "camera", "usb", "internet", "app-window", "full"}
seen = set()
for row in rows:
    key = row["family"], row["id"]
    assert key not in seen, key
    seen.add(key)
    assert row["family"] in {"vm", "container"}, key
    assert row["when"] and set(row["when"]) <= tags, key
    assert row["source"] in {"host", "provider"}, key
    assert row["id"] in (providers if row["source"] == "provider" else known), key
    for distro in ("fedora", "debian"):
        for package in row.get(distro, []):
            assert re.fullmatch(r"[a-z0-9][a-z0-9+.-]*", package), (key, package)
    if row.get("installable"):
        assert row.get("fedora") or row.get("debian"), key
assert {("vm", "QEMU_IMG"), ("vm", "LIBVIRT_PYTHON"), ("container", "PODMAN")} <= seen
print(f"Validated {len(rows)} stack requirements")
