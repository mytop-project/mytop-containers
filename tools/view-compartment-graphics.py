#!/usr/bin/python3
"""Show an already-connected VM display or serial stream on Wayland."""

import argparse
import codecs
import os
import socket
import sys


def check_graphics_fd(fd):
    if fd < 3:
        raise ValueError("graphics descriptor must be separate from standard input and output")
    with socket.socket(fileno=os.dup(fd)) as connection:
        if connection.family != socket.AF_UNIX or connection.type != socket.SOCK_STREAM:
            raise ValueError("graphics descriptor must be a Unix stream socket")
        connection.getpeername()
    os.set_inheritable(fd, False)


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
    parser.add_argument("--label", default="Compartment")
    args = parser.parse_args()
    try:
        if args.serial:
            view_serial(args.label)
        else:
            check_graphics_fd(args.graphics_fd)
            view(args.graphics_fd, args.label)
    except (ImportError, OSError, RuntimeError, ValueError) as error:
        print(f"Could not display the VM: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
