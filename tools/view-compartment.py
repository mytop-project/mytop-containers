#!/usr/bin/python3 -I
"""Open a read-only view of one enrolled libvirt execution."""

import argparse
import os
from pathlib import Path
import re
import select
import socket
import stat
import subprocess
import sys
import time
from xml.etree import ElementTree

AGENT = "/usr/bin/mytop-container-agent"
VIEWER = Path(__file__).resolve().with_name("view-compartment-graphics.py")


def verify_lease(compartment, instance, execution):
    try:
        reply = subprocess.run(
            [AGENT, "compartment-execution-current", compartment, instance, execution],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=6,
        )
    except subprocess.TimeoutExpired as error:
        raise RuntimeError("the container agent timed out while checking the VM execution") from error
    except OSError as error:
        raise RuntimeError("could not start the installed container agent to check the VM execution") from error
    if reply.returncode != 0:
        raise RuntimeError("the container agent could no longer confirm this VM viewer's execution")


def start_viewer(label, arguments, *, graphics_fd=None, stdin=None):
    inherited = [] if graphics_fd is None else [graphics_fd]
    wayland_socket = os.environ.get("WAYLAND_SOCKET")
    if wayland_socket is not None:
        wayland_fd = int(wayland_socket)
        if wayland_fd < 3 or wayland_fd in inherited:
            raise RuntimeError("invalid private Wayland descriptor")
        inherited.append(wayland_fd)
    viewer = subprocess.Popen(
        ["/usr/bin/python3", "-I", str(VIEWER), "--label", label, *arguments],
        pass_fds=tuple(inherited),
        stdin=stdin,
    )
    if wayland_socket is not None:
        # Only the UI child should keep this connection alive.
        del os.environ["WAYLAND_SOCKET"]
        os.close(wayland_fd)
    return viewer


def stop_viewer(viewer):
    if viewer.poll() is None:
        viewer.terminate()
        try:
            viewer.wait(timeout=2)
        except subprocess.TimeoutExpired:
            viewer.kill()
            viewer.wait()


def view_serial(args, libvirt, connection, domain, selection):
    stream = connection.newStream(libvirt.VIR_STREAM_NONBLOCK)
    try:
        domain.openConsole(None, stream, libvirt.VIR_DOMAIN_CONSOLE_SAFE)
        verify_lease(*selection)
        viewer = start_viewer(args.compartment, ["--serial"], stdin=subprocess.PIPE)
        try:
            fd = viewer.stdin.fileno()
            os.set_blocking(fd, False)
            pending = b""
            check_again = time.monotonic() + 5
            while viewer.poll() is None:
                if time.monotonic() >= check_again:
                    verify_lease(*selection)
                    check_again = time.monotonic() + 5
                if not pending:
                    data = stream.recv(4096)
                    if data == -2:
                        time.sleep(0.05)
                        continue
                    if not data:
                        break
                    pending = data
                if select.select([], [fd], [], 0.05)[1]:
                    try:
                        pending = pending[os.write(fd, pending):]
                    except BlockingIOError:
                        continue
                    except BrokenPipeError:
                        break
            return viewer.poll() or 0
        finally:
            viewer.stdin.close()
            stop_viewer(viewer)
    finally:
        stream.abort()


def open_view(args, libvirt):
    selection = (args.compartment, args.instance, args.execution)
    verify_lease(*selection)
    connection = libvirt.open("qemu:///session")
    try:
        if connection.getType() != "QEMU" or connection.getURI() != "qemu:///session":
            raise RuntimeError("expected a local QEMU user session")
        domain = connection.lookupByUUIDString(args.instance)
        if domain.UUIDString() != args.instance or not domain.isActive() or domain.ID() <= 0:
            raise RuntimeError("libvirt did not confirm the selected active VM")
        if args.serial:
            return view_serial(args, libvirt, connection, domain, selection)
        graphics = ElementTree.fromstring(domain.XMLDesc(0)).findall("./devices/graphics")
        indices = [index for index, entry in enumerate(graphics) if entry.get("type") == "vnc"]
        if not indices:
            if any(entry.get("type") == "spice" for entry in graphics):
                raise RuntimeError("this VM uses SPICE. The live display viewer requires one VNC display")
            raise RuntimeError("this VM has no VNC display configured")
        if len(indices) > 1:
            raise RuntimeError("this VM has multiple VNC displays. Configure one for the live viewer")
        viewer_socket, provider_socket = socket.socketpair()
        with viewer_socket, provider_socket:
            # Authentication remains in force. Libvirt receives only this peer.
            domain.openGraphics(indices[0], provider_socket.fileno(), 0)
            provider_socket.close()
            verify_lease(*selection)
            graphics_fd = viewer_socket.fileno()
            viewer = start_viewer(args.compartment, ["--graphics-fd", str(graphics_fd)], graphics_fd=graphics_fd)
            viewer_socket.close()
            try:
                while True:
                    try:
                        return viewer.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        verify_lease(*selection)
            finally:
                stop_viewer(viewer)
    finally:
        connection.close()


def session_view_endpoint():
    runtime = Path(os.environ.get("XDG_RUNTIME_DIR", ""))
    display = os.environ.get("WAYLAND_DISPLAY", "")
    if not runtime.is_absolute() or not re.fullmatch(r"wayland-[0-9]+", display):
        raise RuntimeError("the current session has no Carabiner viewer socket")
    endpoint = runtime / f"{display}.compartments"
    metadata = endpoint.lstat()
    if metadata.st_uid != os.getuid() or not stat.S_ISSOCK(metadata.st_mode):
        raise RuntimeError("the Carabiner viewer socket could not be authenticated")
    return endpoint


def request_session_view(args):
    endpoint = session_view_endpoint()
    fields = (args.compartment, args.instance, args.execution)
    if args.serial:
        fields += ("serial",)
    record = " ".join(fields).encode("ascii")
    with socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM) as request:
        request.settimeout(37)
        request.bind(b"\0mytop-view-" + os.urandom(16).hex().encode("ascii"))
        request.connect(str(endpoint))
        request.send(record)
        try:
            reply = request.recv(32)
        except TimeoutError:
            raise RuntimeError(
                "Carabiner did not confirm whether the viewer opened. Check for an open VM window before retrying."
            ) from None
    if reply == b"duplicate":
        print("This VM view is already open or starting.", file=sys.stderr)
        return 3
    if reply != b"accepted":
        reasons = {
            b"busy": "all four live VM viewing slots are in use",
            b"locked": "unlock Lavender before opening a live VM view",
            b"invalid": "Carabiner refused the selected workload identity",
            b"unavailable": "the viewer closed before it opened a window; check the VM execution and console or graphics settings",
            b"timeout": "the viewer did not open a window in time",
        }
        raise RuntimeError(reasons.get(reply, "Carabiner could not start the private viewer"))
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", action="store_true", help="view serial output with no guest input")
    parser.add_argument("--through-compositor", action="store_true", help="request a private Wayland viewer from Carabiner")
    parser.add_argument("--available", action="store_true", help="check that the viewer and its dependencies are installed")
    parser.add_argument("compartment", nargs="?")
    parser.add_argument("instance", nargs="?")
    parser.add_argument("execution", nargs="?")
    args = parser.parse_args()
    if args.available:
        try:
            if not os.access(AGENT, os.X_OK):
                raise RuntimeError("the installed container agent executable is missing or cannot run")
            if not VIEWER.is_file():
                raise RuntimeError("the VM viewer helper is missing. Reinstall the VM support package")
            import gi
            import libvirt
            gi.require_version("Gtk", "3.0")
            if not args.serial:
                gi.require_version("GtkVnc", "2.0")
            if args.through_compositor:
                session_view_endpoint()
        except (ImportError, OSError, RuntimeError, ValueError) as error:
            if args.through_compositor:
                print(f"Live VM view is unavailable: {error}", file=sys.stderr)
            return 1
        return 0
    if not all((args.compartment, args.instance, args.execution)):
        parser.error("specify a compartment ID, VM UUID, and execution ID")
    if not re.fullmatch(r"[a-z][a-z0-9-]{0,63}", args.compartment):
        parser.error("use an enrolled compartment ID")
    if not re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", args.instance):
        parser.error("use the VM UUID from the compartment inventory")
    if not re.fullmatch(r"[0-9a-f]{64}", args.execution):
        parser.error("use the execution ID from the compartment capability report")
    try:
        if args.through_compositor:
            return request_session_view(args)
        import libvirt
        try:
            return open_view(args, libvirt)
        except libvirt.libvirtError as error:
            raise RuntimeError(str(error)) from error
    except (ImportError, OSError, RuntimeError, ValueError, subprocess.SubprocessError, ElementTree.ParseError) as error:
        kind = "serial output" if args.serial else "display"
        print(f"Could not open the VM {kind}: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
