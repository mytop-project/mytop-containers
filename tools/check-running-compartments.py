#!/usr/bin/env python3
"""Check the #985 four-workload fixture through an installed container agent."""
import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import time


SCRIPT = Path(__file__).resolve()
# The Fedora verifier and viewer are installed alongside the system client.
# The source-tree verifier also supports an agent installed elsewhere.
BIN_DIR = SCRIPT.parent if SCRIPT.name == "mytop-check-running-compartments" else None
AGENT = str(BIN_DIR / "mytop-container-agent") if BIN_DIR else "mytop-container-agent"
VIEWER = str(BIN_DIR / "mytop-view-compartment") if BIN_DIR else "mytop-view-compartment"


def request(*args, expected_exit=0):
    result = subprocess.run(
        [AGENT, *args], stdout=subprocess.PIPE, text=True, timeout=35,
    )
    require(result.returncode == expected_exit, f"{args[0]} exited with status {result.returncode}")
    return json.loads(result.stdout)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def workload_execution(row):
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


def check_viewer_lease(vm, expected_exit=0):
    result = subprocess.run([AGENT, "compartment-execution-current", *vm], timeout=8)
    require(result.returncode == expected_exit, f"The live viewer lease for {vm[0]} returned {result.returncode}")


def open_live_view(vm, serial=False, expected_exit=0):
    options = ["--serial"] if serial else []
    result = subprocess.run(
        [VIEWER, "--through-compositor", *options, *vm], timeout=40,
        stderr=subprocess.PIPE if expected_exit else None,
    )
    kind = "serial window" if serial else "display window"
    require(
        result.returncode == expected_exit,
        f"Live {kind} request for {vm[0]} returned {result.returncode}, expected {expected_exit}",
    )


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


def statuses(ids):
    selected = {}
    for row in request("compartment-statuses"):
        compartment = row["id"]
        if compartment in ids:
            require(compartment not in selected, f"The agent reported {compartment} more than once")
            selected[compartment] = row
    return selected


def lifecycle(operation, row, execution=None):
    instance = row["runtime"]["instanceId"]
    args = ("--execution", execution) if execution else ()
    reply = request(f"compartment-{operation}", row["id"], "--instance", instance, *args)
    require(
        reply.get("type") == "completed" and reply.get("operation") == operation
        and reply.get("containerId") == instance,
        f"The agent did not confirm {operation} for {row['id']}",
    )


def wait_for_state(baseline, target, state, timeout=15):
    wait_for_states(baseline, {target: state}, timeout)


def wait_for_states(baseline, targets, timeout=15):
    deadline = time.monotonic() + timeout
    while True:
        current = statuses(baseline)
        require(current.keys() == baseline.keys(), "A workload disappeared during the lifecycle check")
        require(
            all(row["runtime"] == baseline[key]["runtime"] for key, row in current.items()),
            "A workload binding changed during the lifecycle check",
        )
        require(
            all(row["state"] == "running" for key, row in current.items() if key not in targets),
            f"A sibling stopped reporting running while checking {', '.join(targets)}",
        )
        pending = [
            f"{key} did not reach {wanted}"
            for key, wanted in targets.items()
            if current[key]["state"] not in (wanted if isinstance(wanted, tuple) else (wanted,))
        ]
        if not pending:
            return
        require(time.monotonic() < deadline, "; ".join(pending))
        time.sleep(0.5)


def require_same_executions(rows, expected):
    for row, execution in zip(rows, expected):
        require(workload_execution(row) == execution, f"{row['id']} changed execution during the check")


def restore_unconfirmed_pause(row, execution):
    key = row["id"]
    try:
        current = statuses({key}).get(key)
        if current and current["runtime"] == row["runtime"] and current["state"] == "paused":
            lifecycle("resume", row, execution)
    except (KeyError, TypeError, ValueError, OSError, subprocess.SubprocessError) as error:
        print(f"Could not restore {key} after an unconfirmed pause: {error}", file=sys.stderr)


def check_lifecycle(baseline, vm_rows, vms):
    executions = {vm[0]: vm[2] for vm in vms}
    podman_rows = [row for row in baseline.values() if row["runtime"]["backend"] == "ROOTLESS_PODMAN"]
    all_rows = [*podman_rows, *vm_rows]
    all_executions = [*map(workload_execution, podman_rows), *vms]
    for key, row in baseline.items():
        execution = executions.get(key)
        try:
            lifecycle("pause", row, execution)
        except (KeyError, TypeError, ValueError, OSError, subprocess.SubprocessError):
            restore_unconfirmed_pause(row, execution)
            raise
        try:
            wait_for_state(baseline, key, "paused")
        finally:
            lifecycle("resume", row, execution)
        wait_for_state(baseline, key, "running")
        require_same_executions(all_rows, all_executions)
        print(f"Pausing and resuming {key} left the other three workloads running.")

    pairs = ((podman_rows[0], vm_rows[0]), tuple(podman_rows), tuple(vm_rows))
    with ThreadPoolExecutor(max_workers=2) as workers:
        for pair in pairs:
            pauses = [workers.submit(lifecycle, "pause", row, executions.get(row["id"])) for row in pair]
            try:
                for pause in pauses:
                    pause.result()
                wait_for_states(baseline, {row["id"]: "paused" for row in pair})
            finally:
                resumes = [
                    workers.submit(
                        lifecycle, "resume", row, executions.get(row["id"]),
                    ) if pause.exception() is None else workers.submit(
                        restore_unconfirmed_pause, row, executions.get(row["id"]),
                    )
                    for row, pause in zip(pair, pauses)
                ]
                for resume in resumes:
                    resume.result()
            wait_for_states(baseline, {row["id"]: "running" for row in pair})
            require_same_executions(all_rows, all_executions)
            print(f"Concurrent lifecycle requests for {pair[0]['id']} and {pair[1]['id']} left both siblings running.")


def restart_workload(baseline, selected, stopped_states, execution=None):
    key = selected["id"]
    try:
        lifecycle("stop", selected, execution)
        wait_for_state(baseline, key, stopped_states, timeout=60)
    except (KeyError, TypeError, ValueError, OSError, subprocess.SubprocessError):
        # The stop may have taken effect even when its reply was lost.
        try:
            deadline = time.monotonic() + 10
            while True:
                current = statuses({key}).get(key)
                if not current or current["runtime"] != selected["runtime"]:
                    break
                if current["state"] in stopped_states:
                    lifecycle("start", selected)
                    break
                if current["state"] not in ("stopping", "shutting-down") or time.monotonic() >= deadline:
                    break
                time.sleep(0.5)
        except (KeyError, TypeError, ValueError, OSError, subprocess.SubprocessError) as error:
            print(f"Could not restore {key} after the restart check failed: {error}", file=sys.stderr)
        raise
    lifecycle("start", selected)
    wait_for_state(baseline, key, "running")


def check_container_restart(baseline, container_id):
    selected = baseline[container_id]
    before = workload_execution(selected)
    siblings = [row for key, row in baseline.items() if key != container_id]
    sibling_executions = [workload_execution(row) for row in siblings]
    restart_workload(baseline, selected, ("stopped", "exited"))
    after = workload_execution(selected)
    require(after[:2] == before[:2] and after[2] != before[2], f"{container_id} did not report a fresh execution")
    require_same_executions(siblings, sibling_executions)
    print(f"Restarting {container_id} changed its execution while its siblings kept running.")


def check_vm_restart(baseline, vm_id, vm_rows, vms):
    require_same_executions(vm_rows, vms)
    before = next(vm for vm in vms if vm[0] == vm_id)
    other = next(vm for vm in vms if vm[0] != vm_id)
    selected = baseline[before[0]]
    containers = [row for row in baseline.values() if row["runtime"]["backend"] == "ROOTLESS_PODMAN"]
    container_executions = [workload_execution(row) for row in containers]
    sibling = baseline[other[0]]
    restart_workload(baseline, selected, ("shutoff",), before[2])
    after = workload_execution(selected)
    require(after[:2] == before[:2] and after[2] != before[2], f"{vm_id} did not report a fresh execution")
    require(workload_execution(sibling) == other, "The sibling VM did not keep its execution")
    check_viewer_lease(before, expected_exit=2)
    check_viewer_lease(after)
    check_viewer_lease(other)
    stale_requests = (
        ("compartment-display", *before[:2], "--execution", before[2]),
        ("compartment-console", *before[:2], "--execution", before[2]),
        ("compartment-capabilities", *before[:2], "--execution", before[2]),
        ("compartment-stop", before[0], "--instance", before[1], "--execution", before[2]),
        ("compartment-pause", before[0], "--instance", before[1], "--execution", before[2]),
    )
    for verb, *args in stale_requests:
        stale = request(verb, *args, expected_exit=2)
        require(
            stale.get("type") == "unavailable" and "selected execution has changed" in stale.get("reason", ""),
            f"{verb} did not refuse the old execution as stale",
        )
    wait_for_state(baseline, vm_id, "running")
    require(workload_execution(selected) == after, "The replacement VM did not keep its execution")
    require(workload_execution(sibling) == other, "The sibling VM did not keep its execution")
    try:
        lifecycle("pause", selected, after[2])
    except (KeyError, TypeError, ValueError, OSError, subprocess.SubprocessError):
        restore_unconfirmed_pause(selected, after[2])
        raise
    try:
        wait_for_state(baseline, vm_id, "paused")
        stale = request("compartment-resume", before[0], "--instance", before[1],
                        "--execution", before[2], expected_exit=2)
        require(
            stale.get("type") == "unavailable" and "selected execution has changed" in stale.get("reason", ""),
            "Resume did not refuse the old execution as stale",
        )
        wait_for_state(baseline, vm_id, "paused")
    finally:
        current = statuses(baseline).get(vm_id)
        if current and current["state"] == "paused":
            lifecycle("resume", selected, after[2])
    wait_for_state(baseline, vm_id, "running")
    require_same_executions(containers, container_executions)
    require(workload_execution(selected) == after, "The replacement VM did not keep its execution")
    require(workload_execution(sibling) == other, "The sibling VM did not keep its execution")
    print(f"Restarting {vm_id} changed its execution while its siblings kept running.")
    return after


def start_workloads(baseline):
    failures = []
    with ThreadPoolExecutor(max_workers=4) as workers:
        starts = {key: workers.submit(lifecycle, "start", row) for key, row in baseline.items()}
        for key, start in starts.items():
            try:
                start.result()
            except (KeyError, TypeError, ValueError, OSError, subprocess.SubprocessError) as error:
                failures.append(f"{key}: {error}")
    require(not failures, "Start was not confirmed for " + "; ".join(failures)
            + ". Inspect all four workloads before retrying.")


def check_serial_markers(vms, samples, markers):
    for index, (vm, sample) in enumerate(zip(vms, samples)):
        own = markers[vm[0]]
        sibling = markers[vms[1 - index][0]]
        require(own in sample and sibling not in sample, f"Serial content did not match the expected guest for {vm[0]}")


def check_display_digests(vms, samples, digests):
    for vm, sample in zip(vms, samples):
        require(hashlib.sha256(sample).hexdigest() == digests[vm[0]],
                f"Display snapshot did not match the expected guest for {vm[0]}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("compartment", nargs=4, metavar="COMPARTMENT_ID")
    parser.add_argument("--start-stopped", action="store_true",
                        help="Start all four disposable workloads concurrently and leave them running")
    parser.add_argument("--exercise-lifecycle", action="store_true", help="Pause and resume each disposable workload")
    parser.add_argument("--restart-container", metavar="COMPARTMENT_ID", help="Stop and start the selected disposable Podman container")
    parser.add_argument("--restart-vm", metavar="COMPARTMENT_ID", help="Stop and start the selected disposable VM")
    parser.add_argument("--open-live-views", action="store_true",
                        help="Open and leave both live display and serial windows in the current Carabiner session")
    parser.add_argument("--expect-serial", action="append", nargs=2, default=[], metavar=("COMPARTMENT_ID", "MARKER"),
                        help="Check this VM's serial marker, supplied once per VM")
    parser.add_argument("--expect-display-sha256", action="append", nargs=2, default=[],
                        metavar=("COMPARTMENT_ID", "SHA256"), help="Check a stable display snapshot, once per VM")
    options = parser.parse_args()
    ids = set(options.compartment)
    require(len(ids) == 4, "Supply four distinct compartment IDs")
    running = statuses(ids)
    require(set(running) == ids, "The agent did not report all four selected workloads")
    by_backend = {"ROOTLESS_PODMAN": [], "LIBVIRT_QEMU_SESSION": []}
    for row in running.values():
        by_backend[row["runtime"]["backend"]].append(row)
    for backend, rows in by_backend.items():
        instances = {row["runtime"]["instanceId"] for row in rows}
        require(
            len(instances) == 2 and all(isinstance(instance, str) and instance.strip() for instance in instances),
            f"Expected two distinct {backend} workloads with nonempty instance IDs",
        )

    vm_rows = by_backend["LIBVIRT_QEMU_SESSION"]
    if options.restart_container:
        require(any(row["id"] == options.restart_container for row in by_backend["ROOTLESS_PODMAN"]),
                "Select one of the two disposable Podman containers for --restart-container")
    if options.restart_vm:
        require(any(row["id"] == options.restart_vm for row in vm_rows), "Select one of the two disposable VMs for --restart-vm")
    markers = {vm_id: marker.encode() for vm_id, marker in options.expect_serial}
    if options.expect_serial:
        require(
            len(options.expect_serial) == 2 and markers.keys() == {row["id"] for row in vm_rows}
            and all(markers.values()) and len(set(markers.values())) == 2,
            "Supply one distinct nonempty serial marker per VM",
        )
    digests = {vm_id: digest.lower() for vm_id, digest in options.expect_display_sha256}
    if options.expect_display_sha256:
        require(
            len(options.expect_display_sha256) == 2 and digests.keys() == {row["id"] for row in vm_rows}
            and all(re.fullmatch(r"[0-9a-f]{64}", digest) for digest in digests.values())
            and len(set(digests.values())) == 2,
            "Supply one distinct SHA-256 display digest per VM",
        )
    if options.start_stopped:
        stopped_states = {"ROOTLESS_PODMAN": {"created", "stopped", "exited"},
                          "LIBVIRT_QEMU_SESSION": {"shutoff"}}
        require(all(row["state"] in stopped_states[backend]
                    for backend, rows in by_backend.items() for row in rows),
                "All four workloads must be stopped before --start-stopped")
        start_workloads(running)
        wait_for_states(running, dict.fromkeys(ids, "running"), timeout=60)
        after_start = statuses(ids)
        require(after_start.keys() == running.keys() and all(
            row["runtime"] == running[key]["runtime"] for key, row in after_start.items()
        ), "A workload binding changed after the concurrent start")
        running = after_start
    require(all(row["state"] == "running" for row in running.values()), "All four workloads must be running")
    vms = [workload_execution(row) for row in vm_rows]
    require(vms[0][2] != vms[1][2], "The VMs reported the same execution ID")
    with ThreadPoolExecutor(max_workers=2) as workers:
        list(workers.map(check_viewer_lease, vms))
        for verb, key in (
            ("compartment-display", "imageBase64"),
            ("compartment-console", "outputBase64"),
        ):
            first, second = workers.map(lambda vm: preview(verb, key, vm), vms)
            require(first != second, f"{verb} produced identical data. Configure distinct content on the two test VMs.")
            if digests and verb == "compartment-display":
                check_display_digests(vms, (first, second), digests)
            if markers and verb == "compartment-console":
                check_serial_markers(vms, (first, second), markers)

    after = statuses(ids)
    require(after == running, "Workload state or identity changed during the preview checks")
    require_same_executions(vm_rows, vms)
    if options.open_live_views:
        viewer = subprocess.run([VIEWER, "--available", "--through-compositor"], timeout=8)
        require(viewer.returncode == 0,
                "Live VM views need the viewer dependencies and an active Carabiner session.")
    if options.exercise_lifecycle:
        check_lifecycle(running, vm_rows, vms)
    if options.restart_container:
        check_container_restart(running, options.restart_container)
    if options.restart_vm:
        replacement = check_vm_restart(running, options.restart_vm, vm_rows, vms)
        vms = [replacement if vm[0] == options.restart_vm else vm for vm in vms]
    print("Four workloads confirmed running with distinct, concurrent VM display and serial previews.")
    if options.open_live_views:
        require_same_executions(vm_rows, vms)
        with ThreadPoolExecutor(max_workers=2) as workers:
            list(workers.map(open_live_view, vms))
            # Check before all slots fill, so a generic busy reply cannot pass.
            open_live_view(vms[0], expected_exit=3)
            list(workers.map(lambda vm: open_live_view(vm, serial=True), vms))
        # Run one check per open window, including simultaneous requests for
        # the display and serial leases of the same VM execution.
        with ThreadPoolExecutor(max_workers=4) as workers:
            list(workers.map(check_viewer_lease, vms + vms))
        require(statuses(ids) == running, "The workload inventory or states changed while opening live viewers")
        require_same_executions(vm_rows, vms)
        print("Carabiner confirmed four live VM windows. Check the guest markers and capture revocation in the session.")


if __name__ == "__main__":
    try:
        main()
    except (KeyError, TypeError, ValueError, OSError, subprocess.SubprocessError) as error:
        print(f"Compartment check failed: {error}", file=sys.stderr)
        sys.exit(1)
