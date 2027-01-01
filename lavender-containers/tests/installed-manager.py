"""Drive the installed desktop ID under Xvfb. Never contact a real provider."""
import json
import os
from pathlib import Path
import socket
import struct
import subprocess
import sys
import threading
import time

from gi.repository import Gio
from PIL import ImageGrab

out = Path("proof").resolve()
runtime = Path(os.environ["XDG_RUNTIME_DIR"])
# The checks below read the window's /proc entries, which a non-dumpable process hides. A dumpable window is only
# allowed to read by the daemon, and this fixture answers for the daemon.
os.environ["RAINBOW_ENVIRONMENT_MANAGER_DUMPABLE"] = "1"
agent = runtime / "rainbow-virtd"
agent.mkdir()
instance = "a" * 64
kind = "ROOTLESS_PODMAN"
entry = {"id": "demo", "name": "Demo", "instanceId": instance, "state": "exited",
         "kind": kind, "actions": ["START"], "display": False, "console": False, "exportable": False}
# The manager sends the command-line verbs over the daemon's socket (tracker #1037); each is logged as the client's
# command line was.
calls = out / "agent.log"
calls.touch()
verbs = {
    f"discover {kind}": {"backend": kind, "workloads": [{"name": "Demo", "instanceId": instance, "enrolledCompartmentId": None}],
                         "truncated": False},
    f"enroll demo Demo {kind} {instance}": {"compartmentId": "demo", "instanceId": instance},
}
server = socket.socket(socket.AF_UNIX)
server.bind(str(agent / "agent.sock"))
server.listen()
initial = threading.Event()
manager_pid = None
updated = threading.Event()
requests = []


def read_request(conn):
    """One request in the daemon's framed mode ("\\0RV3", then length and id, big-endian), or one text line."""
    stream = conn.makefile("rb")
    head = stream.read(4)
    if head == b"\0RV3":
        length, ident = struct.unpack(">II", stream.read(8))
        return stream.read(length).decode(), ident
    return (head + stream.readline()).decode().strip(), None


def send_reply(conn, reply, ident):
    body = json.dumps(reply).encode()
    if ident is None:
        conn.sendall(body + b"\n")
    else:
        conn.sendall(struct.pack(">II", len(body), ident) + body)


def serve():
    global manager_pid
    enrolled = False
    while True:
        conn, _ = server.accept()
        with conn:
            body, ident = read_request(conn)
            verb, _, arguments = body.partition(" ")
            if arguments.startswith("["):
                words = " ".join([verb] + json.loads(arguments))
                with calls.open("a") as log:
                    log.write(words + "\n")
                print(words, flush=True)
                send_reply(conn, verbs.get(words, {"type": "failed", "reason": "Unexpected request"}), ident)
                continue
            line = body if ident is None else "@proto=2 " + body
            requests.append(line)
            print(line, flush=True)
            if line == "@proto=2 reload-inventory":
                enrolled = True
                reply = {"type": "reloaded", "compartments": [{"id": "demo", "runtime": {"instanceId": instance}}]}
            elif line.startswith("@proto=2 desktop-snapshot"):
                reply = {"cursor": 0, "events": [], "reset": False, "workloads": [entry] if enrolled else []}
                if manager_pid is None:
                    creds = conn.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize("3i"))
                    manager_pid = str(struct.unpack("3i", creds)[0])
                (updated if enrolled else initial).set()
            else:
                reply = {"error": "Unexpected request"}
            send_reply(conn, reply, ident)


def xdo(*args):
    return subprocess.check_output(["xdotool", *args], text=True).strip()


def capture(name):
    time.sleep(0.6)
    ImageGrab.grab(xdisplay=os.environ["DISPLAY"]).save(out / (name + ".png"))


threading.Thread(target=serve, daemon=True).start()
app = Gio.DesktopAppInfo.new("mytop-containers.desktop")
assert app.get_filename() == "/usr/lib/lavender/share/applications/mytop-containers.desktop"
assert app.get_executable() == "/usr/bin/rainbow-environment-manager"
assert "Legacy" in app.list_actions()
print(app.get_filename(), app.get_commandline(), flush=True)
assert app.launch([], None)
assert initial.wait(15), "The installed entry did not request the inventory"
if "--published" in sys.argv:
    capture("published-inventory")
    # A second invocation hands off to the original window and exits.
    start = len(requests)
    subprocess.run([app.get_executable(), "--create"], check=True, timeout=8)
    time.sleep(2)
    assert any("providers" in line or "host-capabilities" in line for line in requests[start:]), requests
    capture("published-create")
    sys.exit(0)
capture("01-empty")
# Locate the same process that requested the inventory, independent of the translated window title.
window = xdo("search", "--sync", "--onlyvisible", "--pid", manager_pid).splitlines()[0]
pid = xdo("getwindowpid", window)
assert pid == manager_pid
assert os.readlink(f"/proc/{pid}/exe") == app.get_executable()
maps = Path(f"/proc/{pid}/maps").read_text()
assert "/usr/lib/lavender/lib64/qt6/qml/Lavender/Containers/liblavendercontainersplugin.so" in maps
assert "/usr/lib/lavender/lib64/liblavendercontainers.so" in maps
xdo("windowfocus", "--sync", window)
# Four navigation controls, Create environment, then Find containers. This is the direct
# first-run discovery action, rather than opening an intermediate provider-choice screen.
xdo("key", "Tab", "Tab", "Tab", "Tab", "Tab", "Tab", "space")
capture("03-discovery")
assert calls.read_text().splitlines() == [f"discover {kind}"]
# From the focused Rootless Podman provider button: session, system-libvirt, Search again, then Enroll.
xdo("key", "Tab", "Tab", "Tab", "Tab", "space")
capture("04-result")
assert updated.wait(5)
assert calls.read_text().splitlines() == [f"discover {kind}", f"enroll demo Demo {kind} {instance}"]
assert all(r.startswith("@proto=2 desktop-snapshot") or r == "@proto=2 reload-inventory" for r in requests)
assert requests.count("@proto=2 reload-inventory") == 1
print("Installed desktop entry enrolled Demo and received exited status", flush=True)
