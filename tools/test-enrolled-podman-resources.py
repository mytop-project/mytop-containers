#!/usr/bin/env python3
"""Explicit live qualification against an isolated rootless Podman fixture only.

Requires an already-local image with 'sleep', a non-root user, cgroup v2 and
the installed agent. Never pulls an image or changes a resource controller.
"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time
import uuid


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("agent", type=Path)
    parser.add_argument("--image", required=True, help="Already-local fixture image containing sleep")
    args = parser.parse_args()
    agent = str(args.agent.resolve(strict=True))
    assert os.getuid() != 0, "Test requires the current rootless user"
    env = dict(os.environ)
    env.pop("CONTAINER_HOST", None)
    env.pop("CONTAINER_CONNECTION", None)
    env.pop("MYTOP_PODMAN_CONTAINER_ID", None)

    def podman(*command):
        return subprocess.run(["/usr/bin/podman", "--remote=false", *command], env=env,
                              check=True, capture_output=True, text=True, timeout=30).stdout.strip()

    assert podman("info", "--format", "{{.Host.Security.Rootless}}") == "true"
    podman("image", "exists", args.image)
    runtime = Path(env["XDG_RUNTIME_DIR"])
    with tempfile.TemporaryDirectory(prefix="rb-resource-", dir=runtime) as socket_dir, \
            tempfile.TemporaryDirectory(prefix=".resource-fixture-", dir=Path.cwd()) as config_dir:
        endpoint = Path(socket_dir) / "agent.sock"
        config = Path(config_dir) / "compartments.json"
        daemon = None
        container_id = None
        try:
            name = "rainbow-resource-fixture-" + uuid.uuid4().hex[:12]
            container_id = podman("run", "--detach", "--pull=never", "--network=none",
                                  "--read-only", "--cap-drop=all", "--security-opt=no-new-privileges",
                                  "--name", name, args.image, "sleep", "180")
            assert len(container_id) == 64 and all(c in "0123456789abcdef" for c in container_id)
            config.write_text(json.dumps([{
                "id": "fixture", "name": "Disposable test workload",
                "runtime": {"backend": "ROOTLESS_PODMAN", "instanceId": container_id},
            }]))
            config.chmod(0o600)
            test_env = {**env, "MYTOP_COMPARTMENTS_FILE": str(config)}
            daemon = subprocess.Popen([agent, "--listen", str(endpoint)], env=test_env,
                                      stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
            deadline = time.monotonic() + 15
            while not endpoint.is_socket():
                if daemon.poll() is not None or time.monotonic() >= deadline:
                    raise RuntimeError("Disposable daemon failed to start")
                time.sleep(0.05)

            def observe():
                result = subprocess.run([agent, "compartment-resource-observations", str(endpoint), "fixture"],
                                        env=test_env, capture_output=True, text=True, timeout=20)
                assert result.returncode in (0, 2), result.stderr
                return json.loads(result.stdout)

            def check_reading():
                pid, group = podman("container", "inspect", "--format",
                                    "{{.State.Pid}} {{.State.CgroupPath}}", container_id).split(" ", 1)
                membership = Path("/proc", pid, "cgroup").read_text().strip().removeprefix("0::")
                assert membership == group or membership.startswith(group + "/")
                scope = Path("/sys/fs/cgroup") / group.lstrip("/")
                assert scope.is_dir() and scope.name == f"libpod-{container_id}.scope"

                def usage():
                    return int(dict(line.split() for line in (scope / "cpu.stat").read_text().splitlines())["usage_usec"])
                before = usage()
                result = observe()
                after = usage()
                assert result["type"] == "bound-readings", result
                assert result["compartmentId"] == "fixture", result
                report = result["report"]
                assert report["scope"] == "ENROLLED_PODMAN_CGROUP_AGGREGATE", report
                assert report["authority"] == "READ_ONLY", report
                assert report["cpu"]["state"] == "OBSERVED", report
                assert before <= report["cpu"]["value"]["usageUsec"] <= after, report
                assert report["memoryCurrentBytes"]["state"] == "OBSERVED", report
                assert report["memoryCurrentBytes"]["value"] >= 0, report
                assert group not in json.dumps(result), "The cgroup path must not cross the public API"
                return result["executionId"]

            first = check_reading()
            podman("container", "stop", "--time=1", container_id)
            stopped = observe()
            assert stopped == {"type": "unavailable", "reason": "EXECUTION_BINDING_UNVERIFIED"}, stopped
            podman("container", "start", container_id)
            second = check_reading()
            assert first != second, "Restart must create a new execution binding"
            print("Real rootless Podman fixture: independently checked CPU and memory, stopped refusal, restart identity change")
        finally:
            if daemon is not None:
                daemon.terminate()
                try:
                    daemon.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    daemon.kill()
                    daemon.wait(timeout=5)
                if daemon.returncode not in (0, -15, 143):
                    print(daemon.stderr.read())
            if container_id is not None:
                podman("container", "rm", "--force", "--", container_id)


if __name__ == "__main__":
    main()
