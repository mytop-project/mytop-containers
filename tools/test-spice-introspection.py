#!/usr/bin/env python3
"""Check the actual SPICE GTK bindings used by the private VM viewer (no VM or network)."""
import ctypes
import ctypes.util
import importlib.util
from pathlib import Path

import gi

gi.require_version("Gtk", "3.0")
gi.require_version("SpiceClientGLib", "2.0")
gi.require_version("SpiceClientGtk", "3.0")
from gi.repository import GObject, Gtk, SpiceClientGLib, SpiceClientGtk


def properties(cls):
    return {prop.name for prop in cls.list_properties()}


def check_viewer_channels():
    # Channel types are C protocol constants, not a ChannelType GI enum.
    # Ask the installed SPICE library to identify the actual viewer allowlist.
    library = ctypes.util.find_library("spice-client-glib-2.0")
    assert library, "SPICE client library not found"
    spice = ctypes.CDLL(library)
    to_name = spice.spice_channel_type_to_string
    to_name.argtypes = [ctypes.c_int]
    to_name.restype = ctypes.c_char_p

    spec = importlib.util.spec_from_file_location(
        "graphics_viewer", Path(__file__).with_name("view-compartment-graphics.py")
    )
    viewer = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(viewer)

    def names(channels):
        values = [to_name(channel) for channel in channels]
        assert all(values), "SPICE returned an unnamed channel"
        return {value.decode("ascii") for value in values}

    default = names(viewer.allowed_channel_types(False))
    microphone = names(viewer.allowed_channel_types(True))
    assert default == {"main", "display", "cursor", "playback"}, default
    assert microphone == default | {"record"}, microphone


def main():
    assert Gtk.init_check()[0], "GTK could not open the CI display"
    assert {"read-only", "enable-audio", "enable-usbredir", "enable-smartcard"} <= properties(SpiceClientGLib.Session)
    assert {"disable-inputs", "grab-keyboard", "grab-mouse", "resize-guest", "scaling"} <= properties(SpiceClientGtk.Display)
    assert {"auto-clipboard", "auto-usbredir"} <= properties(SpiceClientGtk.GtkSession)
    assert "channel-type" in properties(SpiceClientGLib.Channel)
    assert GObject.signal_lookup("open-fd", SpiceClientGLib.Channel.__gtype__)
    assert callable(SpiceClientGLib.Session.open_fd) and callable(SpiceClientGLib.Channel.open_fd)
    assert callable(SpiceClientGtk.Display.new) and callable(SpiceClientGLib.Audio.get)
    assert callable(SpiceClientGtk.GtkSession.get)
    check_viewer_channels()
    assert SpiceClientGLib.ChannelEvent.OPENED != SpiceClientGLib.ChannelEvent.ERROR_AUTH
    session = SpiceClientGLib.Session()
    session.set_property("read-only", True)
    session.set_property("enable-audio", True)
    session.set_property("enable-usbredir", False)
    session.set_property("enable-smartcard", False)
    gtk_session = SpiceClientGtk.GtkSession.get(session)
    gtk_session.set_property("auto-clipboard", False)
    gtk_session.set_property("auto-usbredir", False)
    assert session.get_property("read-only") and not gtk_session.get_property("auto-clipboard")
    print("SPICE GTK binding and view-only property checks passed")


if __name__ == "__main__":
    main()
