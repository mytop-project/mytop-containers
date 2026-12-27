"""Hosted X11 acceptance against installed binaries. No real provider is required."""
import json
import os
from pathlib import Path
import socketserver
import subprocess as sp
import sys
import threading
import time

import gi

gi.require_version("Atspi", "2.0")
from gi.repository import Atspi, Gio
from PIL import ImageGrab, ImageStat

out = Path("evidence")
runtime = Path(os.environ["XDG_RUNTIME_DIR"])
width, height = map(int, sys.argv[1].split("x"))
# The top navigation of tracker #1016, with a piece of text only that page shows.
pages = [("Environments", "Find your environments"), ("Templates and images", "Fedora Toolbox"),
         ("Activity", "No activity yet"), ("Settings", "UI mode")]
desktop = Gio.DesktopAppInfo.new("mytop-containers.desktop")
binary = desktop.get_executable()
if binary != "/usr/bin/rainbow-environment-manager":
    raise RuntimeError(binary)
Atspi.init()
failures = []
requests = []
release = threading.Event()
instance = "a" * 64
start = "@proto=2 compartment-start demo " + instance
inventory = []
tools = runtime / "bin"
tools.mkdir()
for name in ("podman", "distrobox", "virsh", "qemu-system-x86_64", "rainbow-virtd"):
    tool = tools / name
    tool.write_text('#!/bin/sh\necho "$0 $*" >> "$ATTEMPTS"\nexit 127\n')
    tool.chmod(0o755)
os.environ["ATTEMPTS"] = str((out / "direct-exec").resolve())
os.environ["PATH"] = str(tools) + ":" + os.environ["PATH"]


def check(ok, label):
    print("PASS" if ok else "FAIL", label, flush=True)
    if not ok:
        failures.append(label)
    with (out / "checks.jsonl").open("a") as f:
        print(json.dumps(dict(label=label, passed=bool(ok))), file=f)


class Agent(socketserver.StreamRequestHandler):
    def handle(self):
        line = self.rfile.readline(8192).decode().strip()
        requests.append(line)
        with (out / "mock.log").open("a") as f:
            print(line, file=f)
        if line.split()[:2] == ["@proto=2", "desktop-snapshot"]:
            release.wait(10)
            reply = dict(cursor=0, events=[], reset=False, workloads=inventory)
        else:
            reply = dict(error="Mock does not implement this operation")
        try:
            self.wfile.write((json.dumps(reply) + "\n").encode())
        except BrokenPipeError:
            pass


def x(*args):
    return sp.check_output(["xdotool", *map(str, args)], text=True).strip()


def windows():
    try:
        return x("search", "--onlyvisible", "--name", "^Environments$").splitlines()
    except sp.CalledProcessError:
        return []


def wait(query, seconds=6):
    until = time.monotonic() + seconds
    while time.monotonic() < until:
        result = query()
        if result:
            return result
        time.sleep(.15)
    return None


def launch():
    desktop.launch([], None)
    win = wait(windows)[0]
    x("windowsize", win, width, height)
    x("windowfocus", win)
    pid = int(x("getwindowpid", win))
    check(os.readlink(f"/proc/{pid}/exe") == binary, "desktop launched installed executable")
    return win, pid


def walk(node):
    yield node
    for i in range(node.get_child_count()):
        child = node.get_child_at_index(i)
        if child:
            yield from walk(child)


def nodes():
    root = Atspi.get_desktop(0)
    for i in range(root.get_child_count()):
        app = root.get_child_at_index(i)
        if app.get_process_id() != pid:
            continue
        for n in walk(app):
            states = n.get_state_set()
            if not states.contains(Atspi.StateType.SHOWING):
                continue
            r = n.get_extents(Atspi.CoordType.SCREEN)
            yield dict(name=n.get_name(), role=n.get_role_name(),
                       enabled=states.contains(Atspi.StateType.ENABLED),
                       focused=states.contains(Atspi.StateType.FOCUSED),
                       box=[r.x, r.y, r.width, r.height])


def key(*keys):
    x("key", "--clearmodifiers", *keys)
    time.sleep(.25)


def capture(label, expected=None):
    if expected:
        check(wait(lambda: any(expected in n["name"] for n in nodes()), 4),
              label + " exposes " + expected)
    time.sleep(.25)
    rows = list(nodes())
    (out / (label + ".json")).write_text(json.dumps(rows, indent=2))
    geom = dict(s.split("=") for s in x("getwindowgeometry", "--shell", win).splitlines())
    a, b, w, h = (int(geom[k]) for k in ("X", "Y", "WIDTH", "HEIGHT"))
    check((w, h) == (width, height), label + " window dimensions")
    shot = ImageGrab.grab(xdisplay=os.environ["DISPLAY"]).crop((a, b, a+w, b+h))
    shot.save(out / (label + ".png"))
    check(bool(rows), label + " AT-SPI tree present")
    for n in rows:
        if n["role"] in ("push button", "toggle button", "menu item", "combo box"):
            check(n["name"].strip(), label + " accessible " + n["role"] + str(n["box"]))
            left, top, nw, nh = n["box"]
            check(a <= left and left+nw <= a+w and nw > 0 and nh > 0,
                  label + " horizontal fit " + n["name"])
    return rows, ImageStat.Stat(shot.convert("L")).mean[0]


def click(rows, prefix, button=1):
    target = next((n for n in rows if n["name"].startswith(prefix)), None)
    check(target is not None, "find " + prefix)
    if target:
        a, b, w, h = target["box"]
        x("mousemove", a+w//2, b+h//2, "click", button)
        time.sleep(.35)


def scheme(name):
    sp.run(["plasma-apply-colorscheme", name], check=True)
    time.sleep(1)


def close():
    os.kill(pid, 15)
    if not wait(lambda: not windows()):
        raise RuntimeError("manager did not close")


scheme("BreezeLight")
check(sp.run([binary, "--page", "invalid"], timeout=5).returncode == 2, "reject invalid page")
win, pid = launch()
offline, _ = capture("offline", "service is not running")
check(any("New environment" in n["name"] and not n["enabled"] for n in offline),
      "creation disabled offline")
close()

agent = runtime / "rainbow-virtd"
agent.mkdir(exist_ok=True)
server = socketserver.ThreadingUnixStreamServer(str(agent / "agent.sock"), Agent)
threading.Thread(target=server.serve_forever, daemon=True).start()
win, pid = launch()
capture("loading", "Loading environments")
release.set()
empty, light = capture("empty-light", "Find your environments")
for action in ("Find containers", "Find virtual machines"):
    check(any(n["name"] == action and n["enabled"] for n in empty), "first-run accessible " + action)
check(not (out / "direct-exec").exists(), "first-run does not discover automatically")
check(any("New environment" in n["name"] and n["enabled"] for n in empty), "creation enabled")
scheme("BreezeDark")
_, dark = capture("empty-dark", "Find your environments")
check(light - dark > 40, "live Breeze palette change in same process")
for i, (title, marker) in enumerate(pages, 1):
    key("alt+" + str(i))
    rows, _ = capture(title.lower().replace(" ", "-"), marker)
    check(any(n["name"] == title and n["role"] in ("page tab", "push button", "toggle button")
              and n["box"][1] < 80 for n in rows), "navigation button " + title)
    if title == "Settings":
        for mode in ("Simple", "Intermediate", "Advanced"):
            check(any(n["name"] == mode and n["role"] == "radio button" for n in rows), "UI mode " + mode)
        click([n for n in rows if n["role"] == "page tab"], "Providers")
        rows, _ = capture("settings-providers", "Environment service")
        for provider in ("Podman (rootless)", "libvirt and QEMU (user session)", "Distrobox"):
            check(any(provider in n["name"] for n in rows), "provider " + provider)
        check(not any(n["name"].endswith(" Available") for n in rows), "no invented capability")

key("alt+1", "ctrl+n")
capture("guided-create", "What are you trying to run or install?")
key("Escape")
inventory.append(dict(id="demo", instanceId=instance, kind="ROOTLESS_PODMAN", name="Canary",
                      group="QA", state="exited", actions=["START"], display=False,
                      console=False, exportable=False))
wait(lambda: any("Canary" in n["name"] for n in nodes()), 15)
rows, _ = capture("inventory", "Canary,")
click(rows, "Group by")
check(wait(lambda: any(n["name"] == "Group by group" and n["role"] == "menu item" for n in nodes())),
      "group menu opens")
click([n for n in nodes() if n["role"] == "menu item"], "Group by group")
check(wait(lambda: not any(n["name"] == "Group by group" and n["role"] == "menu item" for n in nodes())),
      "group menu closes after selection")
capture("grouped", "QA")
key("ctrl+f")
check(wait(lambda: any(n["name"] == "Search environments" and n["role"] == "text" and n["focused"] for n in nodes())),
      "Ctrl+F focuses search")
sp.run(["xdotool", "type", "absent"], check=True)
filtered, _ = capture("filtered", "No environment matches")
check(not any(n["name"].startswith("Canary,") for n in filtered), "filter hides row")
key("ctrl+a", "BackSpace")
rows, _ = capture("restored", "Canary,")
click(rows, "Canary,", 3)
menu, _ = capture("context", "What it can reach")
for action in ("Start", "Shut Down", "Pause", "Console", "Display"):
    items = [n for n in menu if n["name"] == action and n["role"] in ("menu item", "push button")]
    check(items and all(n["enabled"] == (action == "Start") for n in items), "gate " + action)
key("Escape")
rows, _ = capture("selected")
check(start not in requests, "no automatic start")
if width > 760:
    click(rows, "Start")
    check(wait(lambda: start in requests), "start bound to id and instance")
    capture("rejected", "Mock does not implement")
second = sp.Popen([binary, "--page", "providers"])
try:
    check(wait(lambda: second.poll() is not None, 2) and second.returncode == 0
          and windows() == [win], "second invocation hands off")
    capture("handoff", "Environment service")
finally:
    if second.poll() is None:
        second.terminate()
        second.wait(timeout=4)
close()
server.shutdown()
check(requests.count(start) == int(width > 760), "exact start count")
check(all(r == start or r in ("@proto=2 host-capabilities", "@proto=2 libvirt-capabilities", "@proto=2 providers")
          or r.split()[:2] == ["@proto=2", "desktop-snapshot"] for r in requests),
      "only expected daemon commands")
check(not (out / "direct-exec").exists(), "no direct provider tool invocation via PATH")
if failures:
    sys.exit(str(failures))
