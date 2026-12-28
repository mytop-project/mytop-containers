#!/usr/bin/env python3
"""Exercise the installed resource preview against a disposable real daemon socket."""
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import time


def main():
    executable = str(Path(sys.argv[1]).resolve())
    # Inventory validation rejects configuration under world-writable /tmp.
    # Keep the socket path short, but put the empty config under the checkout.
    with tempfile.TemporaryDirectory(prefix="rainbow-resource-") as workspace, \
            tempfile.TemporaryDirectory(prefix=".rainbow-config-", dir=Path.cwd()) as config_dir:
        runtime = Path(workspace)
        endpoint = runtime / "test" / "agent.sock"
        endpoint.parent.mkdir(mode=0o700)
        config = Path(config_dir)
        env = {**os.environ, "XDG_RUNTIME_DIR": str(runtime), "XDG_CONFIG_HOME": str(config)}
        for setting in ("MYTOP_COMPARTMENTS_FILE", "MYTOP_PODMAN_CONTAINER_ID"):
            env.pop(setting, None)
        daemon = subprocess.Popen(
            [executable, "--listen", str(endpoint)], env=env,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
        )
        try:
            deadline = time.monotonic() + 15
            while not endpoint.is_socket():
                if daemon.poll() is not None or time.monotonic() >= deadline:
                    raise RuntimeError("Disposable daemon failed to start")
                time.sleep(0.05)

            def preview(*scenario):
                process = subprocess.run([executable, "resource-policy-preview", str(endpoint), *scenario],
                                         env=env, check=True, capture_output=True, text=True, timeout=10)
                reply = json.loads(process.stdout)
                assert reply["type"] == "preview", reply
                assert reply["mode"] == "PREVIEW_ONLY", reply
                return reply

            assert preview("NATIVE_PROCESS", "HIDDEN", "MANAGED", "CRITICAL", "NORMAL")["recommendations"] == [
                "LOWER_RELATIVE_CPU_WEIGHT"
            ]
            assert preview("CONTAINER", "HIDDEN", "MANAGED", "NORMAL", "CRITICAL")["recommendations"] == [
                "REQUEST_COOPERATIVE_MEMORY_TRIM"
            ]
            assert preview("VIRTUAL_MACHINE", "FOREGROUND", "MANAGED", "CRITICAL", "CRITICAL")["recommendations"] == []
            reply = preview("SYSTEM_SERVICE", "HIDDEN", "MANAGED", "CRITICAL", "CRITICAL")
            assert reply["reason"] == "SEPARATE_SERVICE_AUTHORITY_REQUIRED" and not reply["recommendations"]
            assert preview("CONTAINER", "HIDDEN", "KEEP_ACTIVE", "CRITICAL", "CRITICAL")["recommendations"] == []
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as peer:
                peer.settimeout(5)
                peer.connect(str(endpoint))
                peer.sendall(b"@proto=2 resource-policy-preview CONTAINER HIDDEN MANAGED CRITICAL NORMAL bad-target\n")
                with peer.makefile("rb") as response:
                    assert json.loads(response.readline()) == {"type": "invalid", "code": "INVALID_SCENARIO"}
            # Existing clients continue to speak the legacy protocol.
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as peer:
                peer.settimeout(5)
                peer.connect(str(endpoint))
                peer.sendall(b"compartments\n")
                with peer.makefile("rb") as response:
                    assert json.loads(response.readline()) == []
            # Read the actual daemon's cgroup independently. In a restricted cgroup namespace,
            # membership can lie outside the visible mount; never treat the mount root as the daemon.
            def native_counters():
                membership = Path(f"/proc/{daemon.pid}/cgroup").read_text().splitlines()
                group = next((line[3:] for line in membership if line.startswith("0::")), None)
                if group is None or not group.startswith("/"):
                    return {}, False
                if any(part in (".", "..") for part in group.split("/")):
                    # Explicitly verify the restricted-namespace negative case later.
                    return {}, True
                # The independent oracle is intentionally restricted to a normal root mount.
                mounts = Path(f"/proc/{daemon.pid}/mountinfo").read_text().splitlines()
                if not any(line.split(" - ", 1)[0].split()[3:5] == ["/", "/sys/fs/cgroup"]
                           and " - cgroup2 " in line for line in mounts):
                    return {}, False
                directory = Path("/sys/fs/cgroup") / group.lstrip("/")
                counters = {}
                for name in ("cpu.stat", "memory.events", "memory.current", "cpu.pressure", "memory.pressure", "io.pressure"):
                    try:
                        content = (directory / name).read_text()
                    except OSError:
                        continue
                    if name.endswith(".pressure"):
                        counters[name] = {
                            line.split()[0]: int(next(field[6:] for field in line.split()[1:] if field.startswith("total=")))
                            for line in content.splitlines() if line.strip()
                        }
                    elif name == "memory.current":
                        counters[name] = int(content.strip())
                    else:
                        counters[name] = {key: int(value) for key, value in (line.split() for line in content.splitlines())}
                return counters, False

            before, hidden_membership = native_counters()
            observations = subprocess.run([executable, "resource-observations", str(endpoint)],
                                          env=env, check=True, capture_output=True, text=True, timeout=10)
            observed = json.loads(observations.stdout)
            after, _ = native_counters()
            assert observed["scope"] == "CURRENT_DAEMON_CGROUP_AGGREGATE"
            assert observed["authority"] == "READ_ONLY"
            assert all(scope["state"] == "UNAVAILABLE" for scope in observed["workloadScopes"])
            assert all(scope["reason"] == ("SYSTEM_AUTHORITY_REQUIRED" if scope["kind"] == "SYSTEM_SERVICE"
                       else "EXECUTION_BINDING_UNVERIFIED") for scope in observed["workloadScopes"])
            for name in ("cpu", "memoryEvents", "memoryCurrentBytes", "cpuPressure", "memoryPressure", "ioPressure"):
                reading = observed[name]
                assert (reading["value"] is not None) == (reading["state"] == "OBSERVED"), reading
                assert (reading["reason"] is not None) == (reading["state"] != "OBSERVED"), reading
            if hidden_membership:
                for name in ("cpu", "memoryEvents", "memoryCurrentBytes", "cpuPressure", "memoryPressure", "ioPressure"):
                    assert observed[name]["state"] == "UNAVAILABLE", observed
                    assert observed[name]["reason"] == "CURRENT_CGROUP_NOT_VISIBLE", observed
            checked = []
            if "cpu.stat" in before and "cpu.stat" in after:
                assert observed["cpu"]["state"] == "OBSERVED", observed
                actual = observed["cpu"]["value"]["usageUsec"]
                assert 0 <= before["cpu.stat"]["usage_usec"] <= actual <= after["cpu.stat"]["usage_usec"]
                checked.append("CPU")
            if "memory.events" in before and "memory.events" in after:
                assert observed["memoryEvents"]["state"] == "OBSERVED", observed
                actual = observed["memoryEvents"]["value"]
                for kernel, wire in (("low", "low"), ("high", "high"), ("max", "max"), ("oom", "oom"),
                                     ("oom_kill", "oomKill"), ("oom_group_kill", "oomGroupKill")):
                    if kernel in before["memory.events"] and kernel in after["memory.events"]:
                        assert before["memory.events"][kernel] <= actual[wire] <= after["memory.events"][kernel]
                checked.append("memory events")
            if "memory.current" in before and "memory.current" in after:
                assert observed["memoryCurrentBytes"]["state"] == "OBSERVED", observed
                assert observed["memoryCurrentBytes"]["value"] >= 0
                # Memory use fluctuates, unlike cumulative counters.
                checked.append("memory current")
            for kernel, wire in (("cpu.pressure", "cpuPressure"), ("memory.pressure", "memoryPressure"), ("io.pressure", "ioPressure")):
                if kernel in before and kernel in after:
                    assert observed[wire]["state"] == "OBSERVED", observed
                    for kind in before[kernel].keys() & after[kernel].keys():
                        sample = observed[wire]["value"][kind]
                        assert before[kernel][kind] <= sample["totalUsec"] <= after[kernel][kind]
                        assert all(0 <= sample[avg] <= 100 for avg in ("avg10", "avg60", "avg300")), sample
                    checked.append(kernel)
            if "--require-live-cgroup" in sys.argv:
                assert {"CPU", "memory events", "memory current", "cpu.pressure", "memory.pressure"} <= set(checked), checked
            if checked:
                print("Native cgroup readings matched independent kernel checks:", ", ".join(checked))
            else:
                print("Independent native accounting unavailable; explicit missing state checked")
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as peer:
                peer.settimeout(5)
                peer.connect(str(endpoint))
                peer.sendall(b"resource-observations /sys/fs/cgroup\n")
                with peer.makefile("rb") as response:
                    assert "scope" not in json.loads(response.readline()), "IPC must not take a cgroup path"
            for target in ("missing-workload", "/sys/fs/cgroup", "missing-workload 123"):
                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as peer:
                    peer.settimeout(5)
                    peer.connect(str(endpoint))
                    peer.sendall(("compartment-resource-observations " + target + "\n").encode())
                    with peer.makefile("rb") as response:
                        refusal = json.loads(response.readline())
                        assert refusal == {"type": "unavailable", "reason": "COMPARTMENT_NOT_VISIBLE"}, refusal
            for command, reason in (
                    ("compartment-cpu-plan missing-workload 512", "COMPARTMENT_NOT_VISIBLE"),
                    ("compartment-cpu-plan /sys/fs/cgroup 512", "INVALID_REQUEST"),
                    ("compartment-cpu-apply missing-workload 512 " + "a" * 32, "INVALID_REQUEST"),
                    ("compartment-memory-plan missing-workload 192", "COMPARTMENT_NOT_VISIBLE"),
                    ("compartment-memory-plan /sys/fs/cgroup 192", "INVALID_REQUEST"),
                    ("compartment-memory-apply missing-workload 192 " + "a" * 32, "INVALID_REQUEST")):
                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as peer:
                    peer.settimeout(5)
                    peer.connect(str(endpoint))
                    peer.sendall((command + "\n").encode())
                    with peer.makefile("rb") as response:
                        refusal = json.loads(response.readline())
                        assert refusal == {"type": "rejected", "reason": reason}, refusal
            print("Persistent CPU/memory IPC refuses unknown IDs, paths and unconfirmed requests")
            print("Compartment resource IPC rejects unknown IDs and arbitrary PID/path selectors")
            print("Resource observations CLI/socket checks passed")
            assert list(config.iterdir()) == [], "Preview and observations must not persist anything"
            print("7 installed daemon resource policy checks passed")
        finally:
            daemon.terminate()
            try:
                daemon.wait(timeout=10)
            except subprocess.TimeoutExpired:
                daemon.kill()
                daemon.wait(timeout=5)
            if daemon.returncode not in (0, -15, 143):
                print(daemon.stderr.read(), file=sys.stderr)


if __name__ == "__main__":
    main()
