#!/usr/bin/env python3
"""Check the #985 four-workload fixture through an installed container agent."""
import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
import json
import re
import subprocess
import sys


def request(*args):
    return json.loads(subprocess.check_output(
        ["mytop-container-agent", *args], text=True, timeout=35,
    ))


def require(condition, message):
    if not condition:
        raise ValueError(message)


def vm_execution(row):
    instance = row["runtime"]["instanceId"]
    report = request("compartment-capabilities", row["id"], instance)
    execution = report.get("executionId", "")
    require(
        report.get("type") == "report" and report.get("compartmentId") == row["id"]
        and report["capabilities"]["runtime"] == row["runtime"]
        and re.fullmatch(r"[0-9a-f]{64}", execution or ""),
        f"Could not confirm the current execution for {row['id']}",
    )
    return row["id"], instance, execution


def preview(verb, payload_key, vm):
    compartment, instance, execution = vm
    reply = request(verb, compartment, instance, "--execution", execution)
    require(
        reply.get("type") == "captured" and reply.get("compartmentId") == compartment
        and reply.get("instanceId") == instance and reply.get("executionId") == execution,
        f"{verb} did not confirm the selected execution for {compartment}",
    )
    data = base64.b64decode(reply[payload_key], validate=True)
    require(data, f"{verb} returned no data for {compartment}")
    return data


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("compartment", nargs=4, metavar="COMPARTMENT_ID")
    ids = set(parser.parse_args().compartment)
    require(len(ids) == 4, "Supply four distinct compartment IDs")
    running = {row["id"]: row for row in request("compartment-statuses") if row["id"] in ids}
    require(set(running) == ids, "The agent did not report all four selected workloads")
    require(all(row["state"] == "running" for row in running.values()), "All four workloads must be running")
    by_backend = {"ROOTLESS_PODMAN": [], "LIBVIRT_QEMU_SESSION": []}
    for row in running.values():
        by_backend[row["runtime"]["backend"]].append(row)
    for backend, rows in by_backend.items():
        require(len({row["runtime"]["instanceId"] for row in rows}) == 2, f"Expected two distinct {backend} workloads")

    vms = [vm_execution(row) for row in by_backend["LIBVIRT_QEMU_SESSION"]]
    require(vms[0][2] != vms[1][2], "The VMs reported the same execution ID")
    with ThreadPoolExecutor(max_workers=2) as workers:
        for verb, key in (
            ("compartment-display", "imageBase64"),
            ("compartment-console", "outputBase64"),
        ):
            first, second = workers.map(lambda vm: preview(verb, key, vm), vms)
            require(first != second, f"{verb} produced identical data. Configure distinct content on the two test VMs.")

    after = {row["id"]: row for row in request("compartment-statuses") if row["id"] in ids}
    require(after == running, "Workload state or identity changed during the preview checks")
    print("Four workloads confirmed running with distinct, concurrent VM display and serial previews.")


if __name__ == "__main__":
    try:
        main()
    except (KeyError, TypeError, ValueError, OSError, subprocess.SubprocessError) as error:
        print(f"Compartment check failed: {error}", file=sys.stderr)
        sys.exit(1)
