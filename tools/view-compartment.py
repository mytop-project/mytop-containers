#!/usr/bin/python3 -I
"""Open a read-only view of one enrolled libvirt execution."""

import argparse
import json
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

AGENT = "/usr/bin/rainbow-virtd"
VIEWER = Path(__file__).resolve().with_name("view-compartment-graphics.py")
# Only these two enrolled kinds are libvirt QEMU domains. Anything else, including an
# unknown future kind, is refused rather than guessed at.
LIBVIRT_URIS = {
    "LIBVIRT_QEMU_SESSION": "qemu:///session",
    "LIBVIRT_QEMU_SYSTEM": "qemu:///system",
}
VIEWABLE_GRAPHICS = ("vnc", "spice")
# One SPICE session opens a handful of channels. A viewer asking for far more is not behaving.
MAX_SPICE_CHANNELS = 32
SPICE_OPEN_REQUEST = b"open"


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


def read_inventory():
    """Return the daemon's enrolled compartments, or raise if they cannot be read exactly."""
    try:
        reply = subprocess.run(
            [AGENT, "compartments"],
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            timeout=8,
        )
    except subprocess.TimeoutExpired as error:
        raise RuntimeError("the container agent timed out while listing enrolled workloads") from error
    except OSError as error:
        raise RuntimeError("could not start the installed container agent to list enrolled workloads") from error
    if reply.returncode != 0 or len(reply.stdout) > 4 * 1024 * 1024:
        raise RuntimeError("the container agent could not list enrolled workloads")
    try:
        entries = json.loads(reply.stdout)
    except ValueError as error:
        raise RuntimeError("the container agent returned an unreadable workload list") from error
    if not isinstance(entries, list):
        raise RuntimeError("the container agent returned an unreadable workload list")
    return entries


def select_enrolled_runtime(entries, compartment, instance):
    """Return (backend, libvirt URI) for exactly this compartment ID and VM UUID, else raise."""
    if not all(isinstance(entry, dict) for entry in entries):
        raise RuntimeError("the container agent returned an unreadable workload list")
    matches = [entry for entry in entries if entry.get("id") == compartment]
    if not matches:
        raise RuntimeError("the selected workload is not enrolled")
    if len(matches) > 1:
        raise RuntimeError("the selected workload ID is enrolled more than once")
    runtime = matches[0].get("runtime")
    if not isinstance(runtime, dict) or runtime.get("instanceId") != instance:
        raise RuntimeError("the enrolled workload is bound to a different VM")
    backend = runtime.get("backend")
    uri = LIBVIRT_URIS.get(backend) if isinstance(backend, str) else None
    if uri is None:
        raise RuntimeError("the enrolled workload is not a libvirt QEMU VM")
    return backend, uri


def select_graphics(xml_text):
    """Return (index, kind) of the one VNC or SPICE display. Several are ambiguous, so refuse."""
    graphics = ElementTree.fromstring(xml_text).findall("./devices/graphics")
    # The index counts every graphics device, as libvirt's openGraphics does.
    viewable = [(index, entry.get("type")) for index, entry in enumerate(graphics) if entry.get("type") in VIEWABLE_GRAPHICS]
    if not viewable:
        raise RuntimeError("this VM has no VNC or SPICE display configured")
    if len(viewable) > 1:
        raise RuntimeError("this VM has multiple VNC or SPICE displays. Configure one for the live viewer")
    return viewable[0]


def spice_microphone(xml_text):
    """True only when the guest has a duplex sound codec wired to SPICE audio, so it can open the SPICE record channel.

    This is read from the domain itself, never from the viewer, so the person's choice made at creation (the duplex codec
    exists only when the microphone was selected) is the single source of the grant.
    """
    devices = ElementTree.fromstring(xml_text).find("./devices")
    if devices is None:
        return False
    spice_ids = {entry.get("id") for entry in devices.findall("audio") if entry.get("type") == "spice"}
    for sound in devices.findall("sound"):
        if not any(codec.get("type") == "duplex" for codec in sound.findall("codec")):
            continue
        if any(audio.get("id") in spice_ids for audio in sound.findall("audio")):
            return True
    return False


def confirm_domain(domain, instance):
    if domain.UUIDString() != instance or not domain.isActive() or domain.ID() <= 0:
        raise RuntimeError("libvirt did not confirm the selected active VM")


def open_graphics_socket(domain, index, selection):
    """Ask libvirt for one private display connection. The caller owns the returned socket."""
    viewer_socket, provider_socket = socket.socketpair()
    try:
        with provider_socket:
            # Authentication remains in force. Libvirt receives only this peer.
            domain.openGraphics(index, provider_socket.fileno(), 0)
        verify_lease(*selection)
    except BaseException:
        viewer_socket.close()
        raise
    return viewer_socket


class SpiceBroker:
    """Hands out one fresh private display connection per SPICE channel.

    The viewer process cannot name a VM or a display: it can only ask for "open", and every
    grant re-checks the same execution lease, VM UUID and graphics index chosen at start.
    """

    def __init__(self, domain, instance, index, selection, limit=MAX_SPICE_CHANNELS, microphone=False):
        self.domain = domain
        self.instance = instance
        self.index = index
        self.selection = selection
        self.limit = limit
        # What the viewer was started with. A grant is refused if the VM no longer agrees.
        self.microphone = microphone
        self.granted = 0

    def grant(self):
        if self.granted >= self.limit:
            raise RuntimeError("the SPICE viewer asked for too many channel connections")
        verify_lease(*self.selection)
        confirm_domain(self.domain, self.instance)
        xml = self.domain.XMLDesc(0)
        if select_graphics(xml) != (self.index, "spice"):
            raise RuntimeError("the selected VM display changed")
        if spice_microphone(xml) != self.microphone:
            raise RuntimeError("the VM's microphone setting changed")
        channel = open_graphics_socket(self.domain, self.index, self.selection)
        self.granted += 1
        return channel


def serve_spice_request(control, broker):
    """Answer one viewer request. Return False once the viewer has closed its end."""
    try:
        request = control.recv(16)
    except BlockingIOError:
        return True
    except OSError:
        return False
    if not request:
        return False
    if request != SPICE_OPEN_REQUEST:
        control.send(b"refused")
        raise RuntimeError("the SPICE viewer sent an unknown request")
    try:
        channel = broker.grant()
    except BaseException:
        try:
            control.send(b"denied")
        except OSError:
            pass
        raise
    with channel:
        socket.send_fds(control, [b"ok"], [channel.fileno()])
    return True


def start_viewer(label, arguments, *, graphics_fd=None, inherit=(), stdin=None):
    inherited = ([] if graphics_fd is None else [graphics_fd]) + list(inherit)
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


def view_vnc(args, domain, index, selection):
    viewer_socket = open_graphics_socket(domain, index, selection)
    with viewer_socket:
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


def supervise_spice(viewer, control, broker, selection, *, interval=5, clock=time.monotonic):
    check_again = clock() + interval
    while True:
        code = viewer.poll()
        if code is not None:
            return code
        if select.select([control], [], [], 0.5)[0] and not serve_spice_request(control, broker):
            # The viewer closed its request channel, so it is exiting.
            try:
                return viewer.wait(timeout=5)
            except subprocess.TimeoutExpired:
                raise RuntimeError("the SPICE viewer closed its request channel but kept running") from None
        if clock() >= check_again:
            verify_lease(*selection)
            check_again = clock() + interval


def view_spice(args, domain, index, selection):
    # Each SPICE channel is its own connection, so the viewer asks for them one at a time
    # over this private channel. It never receives a libvirt handle or a network address.
    parent_end, viewer_end = socket.socketpair(socket.AF_UNIX, socket.SOCK_SEQPACKET)
    with parent_end, viewer_end:
        control_fd = viewer_end.fileno()
        # The record channel is offered only to a VM created with the microphone selected (a duplex codec on SPICE audio).
        microphone = spice_microphone(domain.XMLDesc(0))
        broker = SpiceBroker(domain, args.instance, index, selection, microphone=microphone)
        viewer = start_viewer(
            args.compartment,
            ["--spice-control-fd", str(control_fd)] + (["--microphone"] if microphone else []),
            inherit=[control_fd],
        )
        viewer_end.close()
        try:
            return supervise_spice(viewer, parent_end, broker, selection)
        finally:
            stop_viewer(viewer)


def open_view(args, libvirt):
    selection = (args.compartment, args.instance, args.execution)
    verify_lease(*selection)
    # Use the exact connection the enrolled runtime lives on, never a guess.
    _, uri = select_enrolled_runtime(read_inventory(), args.compartment, args.instance)
    connection = libvirt.open(uri)
    try:
        if connection.getType() != "QEMU" or connection.getURI() != uri:
            raise RuntimeError(f"expected the enrolled local QEMU connection {uri}")
        domain = connection.lookupByUUIDString(args.instance)
        confirm_domain(domain, args.instance)
        if args.serial:
            return view_serial(args, libvirt, connection, domain, selection)
        index, kind = select_graphics(domain.XMLDesc(0))
        if kind == "spice":
            return view_spice(args, domain, index, selection)
        return view_vnc(args, domain, index, selection)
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
                # VNC or SPICE is enough; which one is needed depends on the VM chosen later.
                toolkits = []
                for namespace, version in (("GtkVnc", "2.0"), ("SpiceClientGLib", "2.0"), ("SpiceClientGtk", "3.0")):
                    try:
                        gi.require_version(namespace, version)
                        toolkits.append(namespace)
                    except ValueError:
                        pass
                if "GtkVnc" not in toolkits and not {"SpiceClientGLib", "SpiceClientGtk"} <= set(toolkits):
                    raise RuntimeError("install gtk-vnc2 for VNC or spice-gtk3 for SPICE displays")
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
