#!/usr/bin/python3
"""Show an already-connected VM display or serial stream on Wayland."""

import argparse
import array
import codecs
import os
import socket
import stat
import sys

SPICE_OPEN_REQUEST = b"open"
# Main, display, cursor and playback. Never connect input, USB, smartcard, port, web-dav or
# tunnel channels.
SPICE_ALLOWED_CHANNEL_TYPES = frozenset({1, 2, 4, 5})
# The record channel carries this computer's microphone to the guest. It is allowed only when
# the parent started this viewer with --microphone, which it does only for a VM that was
# created with the microphone selected (a duplex sound codec on SPICE audio).
SPICE_RECORD_CHANNEL_TYPE = 6
SPICE_REPLY_TIMEOUT = 20


def allowed_channel_types(microphone):
    return SPICE_ALLOWED_CHANNEL_TYPES | ({SPICE_RECORD_CHANNEL_TYPE} if microphone else frozenset())


def check_stream_fd(fd, kind=socket.SOCK_STREAM):
    if fd < 3:
        raise ValueError("graphics descriptor must be separate from standard input and output")
    if not stat.S_ISSOCK(os.fstat(fd).st_mode):
        raise ValueError("graphics descriptor must be a Unix socket")
    with socket.socket(fileno=os.dup(fd)) as connection:
        if connection.family != socket.AF_UNIX or connection.type != kind:
            raise ValueError("graphics descriptor must be a Unix socket of the expected type")
        connection.getpeername()
    os.set_inheritable(fd, False)


def check_graphics_fd(fd):
    check_stream_fd(fd)


def receive_channel_fd(control, timeout=SPICE_REPLY_TIMEOUT):
    """Ask the parent for one private display connection. Return an owned descriptor.

    The parent alone decides which VM and display this is. Anything but exactly one valid
    Unix stream socket is refused, and every descriptor received is closed on refusal.
    """
    control.settimeout(timeout)
    control.send(SPICE_OPEN_REQUEST)
    size = array.array("i").itemsize
    message, ancillary, flags, _ = control.recvmsg(16, socket.CMSG_SPACE(size), socket.MSG_CMSG_CLOEXEC)
    received = []
    for level, kind, data in ancillary:
        if level == socket.SOL_SOCKET and kind == socket.SCM_RIGHTS:
            fds = array.array("i")
            fds.frombytes(data[: len(data) - len(data) % size])
            received.extend(fds)
    try:
        if flags & socket.MSG_CTRUNC:
            raise RuntimeError("the VM display request returned too many descriptors")
        if message != b"ok":
            raise RuntimeError("the container agent refused this VM display connection")
        if len(received) != 1:
            raise RuntimeError("the VM display request did not return one descriptor")
        check_stream_fd(received[0])
    except BaseException:
        for fd in received:
            os.close(fd)
        raise
    return received[0]


def provide_channel_fd(control, open_fd):
    """Obtain a fresh connection and hand it to open_fd, which takes ownership if it accepts it."""
    fd = receive_channel_fd(control)
    try:
        accepted = open_fd(fd)
    except BaseException:
        # The toolkit raised before it could take the descriptor.
        os.close(fd)
        raise
    if not accepted:
        # A refusal may or may not have closed the descriptor already. Closing it here could
        # close an unrelated reused number, so leave it: the viewer exits on this error.
        raise RuntimeError("the SPICE toolkit refused a private display connection")


def view(fd, label):
    os.environ["GDK_BACKEND"] = "wayland"
    import gi

    gi.require_version("Gtk", "3.0")
    gi.require_version("GtkVnc", "2.0")
    from gi.repository import Gtk, GtkVnc

    if not Gtk.init_check()[0]:
        raise RuntimeError("cannot connect the VM viewer to Wayland")

    display = GtkVnc.Display()
    display.set_read_only(True)
    display.set_shared_flag(True)
    display.set_scaling(True)
    display.set_keep_aspect_ratio(True)
    window = Gtk.Window(title=f"{label} · VM display · View only")
    # Draw one surface without hidden decoration margins, so it can be shared.
    window.set_decorated(False)
    window.set_default_size(880, 560)
    window.add(display)
    initialized = False
    auth_refused = False

    def show(*_):
        nonlocal initialized
        initialized = True
        window.show_all()

    def refuse_auth(*_):
        nonlocal auth_refused
        auth_refused = True
        display.close()

    display.connect("vnc-initialized", show)
    display.connect("vnc-auth-credential", refuse_auth)
    display.connect("vnc-disconnected", lambda *_: Gtk.main_quit())
    window.connect("destroy", lambda *_: Gtk.main_quit())
    if not display.open_fd(fd):
        raise RuntimeError("could not open the private graphics stream")
    try:
        Gtk.main()
    finally:
        if display.is_open():
            display.close()
    if auth_refused:
        raise RuntimeError("this graphics stream requires credentials the viewer was not given")
    if not initialized:
        raise RuntimeError("the graphics stream closed before sending an image")


def view_spice(control_fd, label, microphone=False):
    os.environ["GDK_BACKEND"] = "wayland"
    import gi

    gi.require_version("Gtk", "3.0")
    gi.require_version("SpiceClientGLib", "2.0")
    gi.require_version("SpiceClientGtk", "3.0")
    from gi.repository import Gtk, SpiceClientGLib, SpiceClientGtk

    if not Gtk.init_check()[0]:
        raise RuntimeError("cannot connect the VM viewer to Wayland")
    control = socket.socket(fileno=control_fd)
    session = SpiceClientGLib.Session()
    # No uri, host or port is ever set: every channel connects only through a descriptor.
    session.set_property("read-only", True)
    session.set_property("enable-audio", True)
    session.set_property("enable-usbredir", False)
    session.set_property("enable-smartcard", False)
    gtk_session = SpiceClientGtk.GtkSession.get(session)
    gtk_session.set_property("auto-clipboard", False)
    gtk_session.set_property("auto-usbredir", False)
    # Attach the standard SPICE audio helper: playback always, and recording only when a record
    # channel is both allowed below and opened by the guest. Without --microphone the channel is
    # never connected, so the host microphone is never captured.
    audio = SpiceClientGLib.Audio.get(session, None)
    if audio is None:
        print("SPICE audio is unavailable" + (": the microphone cannot be shared" if microphone else ""), file=sys.stderr)
        if microphone:
            raise RuntimeError("the SPICE audio helper is unavailable, so the microphone you selected cannot be shared")
    if not session.get_property("read-only") or gtk_session.get_property("auto-clipboard"):
        raise RuntimeError("could not make the SPICE session view only")
    allowed = allowed_channel_types(microphone)

    # Say it in the title, so a person looking at the window knows the guest may be listening.
    window = Gtk.Window(title=f"{label} · VM display · View only" + (" · Microphone shared" if microphone else ""))
    window.set_decorated(False)
    window.set_default_size(880, 560)
    failure = None
    opened = False
    display = None

    def fail(message):
        nonlocal failure
        failure = failure or message
        Gtk.main_quit()

    def open_channel_fd(channel, _with_tls):
        if int(channel.get_property("channel-type")) not in allowed:
            return
        try:
            provide_channel_fd(control, channel.open_fd)
        except (OSError, ValueError, RuntimeError) as error:
            fail(str(error))

    def channel_event(channel, event):
        nonlocal opened
        if event == SpiceClientGLib.ChannelEvent.OPENED:
            if isinstance(channel, SpiceClientGLib.MainChannel):
                opened = True
        elif event == SpiceClientGLib.ChannelEvent.ERROR_AUTH:
            fail("this graphics stream requires credentials the viewer was not given")
        elif event != SpiceClientGLib.ChannelEvent.NONE and isinstance(
            channel, (SpiceClientGLib.MainChannel, SpiceClientGLib.DisplayChannel)
        ):
            Gtk.main_quit()

    def channel_new(_session, channel):
        nonlocal display
        channel.connect("open-fd", open_channel_fd)
        if isinstance(channel, SpiceClientGLib.MainChannel):
            channel.connect("channel-event", channel_event)
        elif isinstance(channel, SpiceClientGLib.DisplayChannel) and display is None:
            if channel.get_property("channel-id") != 0:
                return
            channel.connect("channel-event", channel_event)
            display = SpiceClientGtk.Display.new(session, 0)
            for name, value in (
                ("disable-inputs", True),
                ("grab-keyboard", False),
                ("grab-mouse", False),
                ("resize-guest", False),
                ("scaling", True),
            ):
                display.set_property(name, value)
            window.add(display)
            window.show_all()

    session.connect("channel-new", channel_new)
    window.connect("destroy", lambda *_: Gtk.main_quit())
    try:
        provide_channel_fd(control, session.open_fd)
        Gtk.main()
    finally:
        # GObject's own disconnect(handler_id) shadows SpiceSession.disconnect() in Python, so
        # channels are closed when this process exits and the parent stops handing out sockets.
        control.close()
    if failure:
        raise RuntimeError(failure)
    if not opened or display is None:
        raise RuntimeError("the graphics stream closed before sending an image")


def view_serial(label):
    os.environ["GDK_BACKEND"] = "wayland"
    import gi

    gi.require_version("Gtk", "3.0")
    from gi.repository import GLib, Gtk

    if not Gtk.init_check()[0]:
        raise RuntimeError("cannot connect the serial viewer to Wayland")
    window = Gtk.Window(title=f"{label} · VM serial · View only")
    # Draw one surface without hidden decoration margins, so it can be shared.
    window.set_decorated(False)
    window.set_default_size(880, 560)
    text = Gtk.TextView(editable=False, cursor_visible=False, monospace=True)
    buffer = text.get_buffer()
    scroll = Gtk.ScrolledWindow()
    scroll.add(text)
    window.add(scroll)
    window.connect("destroy", lambda *_: Gtk.main_quit())
    decoder = codecs.getincrementaldecoder("utf-8")(errors="replace")

    def append(fd, condition):
        data = os.read(fd, 4096) if condition & GLib.IO_IN else b""
        if not data:
            Gtk.main_quit()
            return False
        rendered = "".join(char for char in decoder.decode(data) if char.isprintable() or char in "\n\t")
        buffer.insert(buffer.get_end_iter(), rendered)
        excess = buffer.get_char_count() - 65_536
        if excess > 0:
            buffer.delete(buffer.get_start_iter(), buffer.get_iter_at_offset(excess))
        text.scroll_to_iter(buffer.get_end_iter(), 0.0, False, 0.0, 0.0)
        return True

    GLib.io_add_watch(sys.stdin.fileno(), GLib.PRIORITY_DEFAULT, GLib.IO_IN | GLib.IO_HUP | GLib.IO_ERR, append)
    window.show_all()
    Gtk.main()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--graphics-fd", type=int)
    mode.add_argument("--serial", action="store_true")
    mode.add_argument("--spice-control-fd", type=int)
    parser.add_argument("--label", default="Compartment")
    parser.add_argument("--microphone", action="store_true", help="allow the SPICE record channel (the VM was created with the microphone selected)")
    args = parser.parse_args()
    if args.microphone and args.spice_control_fd is None:
        parser.error("--microphone applies to a SPICE display only")
    try:
        if args.serial:
            view_serial(args.label)
        elif args.spice_control_fd is not None:
            check_stream_fd(args.spice_control_fd, socket.SOCK_SEQPACKET)
            view_spice(args.spice_control_fd, args.label, args.microphone)
        else:
            check_graphics_fd(args.graphics_fd)
            view(args.graphics_fd, args.label)
    except (ImportError, OSError, RuntimeError, ValueError) as error:
        print(f"Could not display the VM: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
