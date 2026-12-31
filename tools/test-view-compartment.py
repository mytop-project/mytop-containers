#!/usr/bin/env python3
"""Check VM viewer selection and the SPICE descriptor and error paths without GTK, libvirt or a VM."""
import importlib.util
import json
import os
from pathlib import Path
import socket
import subprocess
import threading
import types
import unittest
from unittest import mock

TOOLS = Path(__file__).resolve().parent
UUID = "11111111-2222-3333-4444-555555555555"
OTHER_UUID = "66666666-7777-8888-9999-aaaaaaaaaaaa"
EXECUTION = "a" * 64


def load(name, filename):
    spec = importlib.util.spec_from_file_location(name, TOOLS / filename)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


viewer = load("view_compartment", "view-compartment.py")
graphics = load("view_compartment_graphics", "view-compartment-graphics.py")

SPICE_XML = "<domain><devices><graphics type='spice'/></devices></domain>"
VNC_XML = "<domain><devices><graphics type='vnc'/></devices></domain>"


def entry(compartment="vm-one", backend="LIBVIRT_QEMU_SYSTEM", instance=UUID):
    return {"id": compartment, "name": "VM", "runtime": {"backend": backend, "instanceId": instance}}


def open_descriptors():
    return len(os.listdir("/proc/self/fd"))


class FakeDomain:
    def __init__(self, xml=SPICE_XML, uuid=UUID, active=True, open_error=None):
        self.xml = xml
        self.uuid = uuid
        self.active = active
        self.open_error = open_error
        self.opened = []

    def UUIDString(self):
        return self.uuid

    def isActive(self):
        return self.active

    def ID(self):
        return 7 if self.active else -1

    def XMLDesc(self, flags):
        return self.xml

    def openGraphics(self, index, fd, flags):
        if self.open_error:
            raise self.open_error
        self.opened.append((index, flags))
        with socket.socket(fileno=os.dup(fd)) as peer:
            peer.sendall(b"display")


class FakeConnection:
    def __init__(self, uri, domain, kind="QEMU"):
        self.uri = uri
        self.domain = domain
        self.kind = kind
        self.closed = False

    def getType(self):
        return self.kind

    def getURI(self):
        return self.uri

    def lookupByUUIDString(self, uuid):
        return self.domain

    def close(self):
        self.closed = True


class SelectionTests(unittest.TestCase):
    def test_session_and_system_choose_their_own_connection(self):
        self.assertEqual(
            viewer.select_enrolled_runtime([entry(backend="LIBVIRT_QEMU_SESSION")], "vm-one", UUID),
            ("LIBVIRT_QEMU_SESSION", "qemu:///session"),
        )
        self.assertEqual(
            viewer.select_enrolled_runtime([entry()], "vm-one", UUID),
            ("LIBVIRT_QEMU_SYSTEM", "qemu:///system"),
        )

    def test_other_enrolled_workloads_do_not_change_the_choice(self):
        entries = [entry("vm-two", "LIBVIRT_QEMU_SESSION", OTHER_UUID), entry(), entry("vm-three", instance=UUID)]
        self.assertEqual(viewer.select_enrolled_runtime(entries, "vm-one", UUID)[1], "qemu:///system")

    def test_ambiguous_or_mismatched_selection_fails_closed(self):
        refused = [
            [],
            [entry(), entry(backend="LIBVIRT_QEMU_SESSION")],
            [entry(instance=OTHER_UUID)],
            [entry(backend="ROOTLESS_PODMAN")],
            [entry(backend="INTEGRATED_CONTAINER")],
            [entry(backend="LIBVIRT_QEMU_FUTURE")],
            [entry(), "not an entry"],
            [{"id": "vm-one", "runtime": "LIBVIRT_QEMU_SYSTEM"}],
            [{"id": "vm-one", "runtime": {"backend": ["LIBVIRT_QEMU_SYSTEM"], "instanceId": UUID}}],
        ]
        for entries in refused:
            with self.subTest(entries=entries), self.assertRaises(RuntimeError):
                viewer.select_enrolled_runtime(entries, "vm-one", UUID)

    def run_inventory(self, **result):
        with mock.patch.object(viewer.subprocess, "run", return_value=types.SimpleNamespace(**result)) as run:
            try:
                return viewer.read_inventory()
            finally:
                self.assertEqual(run.call_args.args[0], [viewer.AGENT, "compartments"])

    def test_inventory_must_be_a_json_list_from_a_successful_agent(self):
        self.assertEqual(self.run_inventory(returncode=0, stdout=json.dumps([entry()]).encode()), [entry()])
        for result in (
            {"returncode": 1, "stdout": b"[]"},
            {"returncode": 0, "stdout": b"not json"},
            {"returncode": 0, "stdout": b"{}"},
            {"returncode": 0, "stdout": b"\xff"},
            {"returncode": 0, "stdout": b" " * (4 * 1024 * 1024 + 1)},
        ):
            with self.subTest(result=result), self.assertRaises(RuntimeError):
                self.run_inventory(**result)

    def test_inventory_agent_failures_are_reported(self):
        for error in (subprocess.TimeoutExpired("agent", 8), FileNotFoundError()):
            with self.subTest(error=error), mock.patch.object(viewer.subprocess, "run", side_effect=error):
                with self.assertRaises(RuntimeError):
                    viewer.read_inventory()


class GraphicsSelectionTests(unittest.TestCase):
    def test_one_display_of_either_kind(self):
        self.assertEqual(viewer.select_graphics(VNC_XML), (0, "vnc"))
        self.assertEqual(viewer.select_graphics(SPICE_XML), (0, "spice"))

    def test_index_counts_every_graphics_device(self):
        xml = "<domain><devices><graphics type='rdp'/><graphics type='spice'/></devices></domain>"
        self.assertEqual(viewer.select_graphics(xml), (1, "spice"))

    def test_none_or_several_viewable_displays_are_refused(self):
        for xml in (
            "<domain><devices/></domain>",
            "<domain><devices><graphics type='sdl'/></devices></domain>",
            "<domain><devices><graphics type='vnc'/><graphics type='vnc'/></devices></domain>",
            "<domain><devices><graphics type='vnc'/><graphics type='spice'/></devices></domain>",
        ):
            with self.subTest(xml=xml), self.assertRaises(RuntimeError):
                viewer.select_graphics(xml)


class OpenViewTests(unittest.TestCase):
    args = types.SimpleNamespace(compartment="vm-one", instance=UUID, execution=EXECUTION, serial=False)

    def open_with(self, enrolled, connection, xml=SPICE_XML):
        connection.domain.xml = xml
        libvirt = types.SimpleNamespace(open=mock.Mock(return_value=connection))
        with mock.patch.object(viewer, "verify_lease") as lease, \
                mock.patch.object(viewer, "read_inventory", return_value=enrolled), \
                mock.patch.object(viewer, "view_spice", return_value=11) as spice, \
                mock.patch.object(viewer, "view_vnc", return_value=12) as vnc:
            try:
                return viewer.open_view(self.args, libvirt), libvirt, lease, spice, vnc
            except RuntimeError as error:
                error.libvirt = libvirt
                raise

    def test_system_spice_uses_the_system_connection_and_the_selected_index(self):
        connection = FakeConnection("qemu:///system", FakeDomain())
        result, libvirt, lease, spice, vnc = self.open_with([entry()], connection)
        self.assertEqual(result, 11)
        libvirt.open.assert_called_once_with("qemu:///system")
        lease.assert_called_once_with("vm-one", UUID, EXECUTION)
        self.assertEqual(spice.call_args.args[1:3], (connection.domain, 0))
        vnc.assert_not_called()
        self.assertTrue(connection.closed)

    def test_session_vnc_still_uses_the_session_connection(self):
        connection = FakeConnection("qemu:///session", FakeDomain())
        result, libvirt, _, spice, vnc = self.open_with(
            [entry(backend="LIBVIRT_QEMU_SESSION")], connection, VNC_XML,
        )
        self.assertEqual(result, 12)
        libvirt.open.assert_called_once_with("qemu:///session")
        spice.assert_not_called()

    def test_a_connection_that_is_not_the_enrolled_one_is_refused(self):
        for connection in (
            FakeConnection("qemu:///session", FakeDomain()),
            FakeConnection("qemu:///system", FakeDomain(), kind="Xen"),
        ):
            with self.subTest(uri=connection.uri, kind=connection.kind), self.assertRaises(RuntimeError):
                self.open_with([entry()], connection)
            self.assertTrue(connection.closed)

    def test_an_unconfirmed_domain_is_refused(self):
        for domain in (FakeDomain(uuid=OTHER_UUID), FakeDomain(active=False)):
            connection = FakeConnection("qemu:///system", domain)
            with self.subTest(uuid=domain.uuid, active=domain.active), self.assertRaises(RuntimeError):
                self.open_with([entry()], connection)
            self.assertTrue(connection.closed)

    def test_nothing_is_opened_when_the_enrolled_runtime_cannot_be_chosen(self):
        connection = FakeConnection("qemu:///system", FakeDomain())
        with self.assertRaises(RuntimeError) as raised:
            self.open_with([entry(), entry()], connection)
        raised.exception.libvirt.open.assert_not_called()


class BrokerTests(unittest.TestCase):
    selection = ("vm-one", UUID, EXECUTION)

    def broker(self, domain=None, **options):
        domain = domain or FakeDomain()
        return viewer.SpiceBroker(domain, UUID, 0, self.selection, **options), domain

    def test_each_grant_is_a_fresh_connection_after_lease_checks(self):
        broker, domain = self.broker()
        with mock.patch.object(viewer, "verify_lease") as lease:
            first, second = broker.grant(), broker.grant()
        with first, second:
            self.assertEqual(first.recv(16), b"display")
            self.assertEqual(second.recv(16), b"display")
            self.assertNotEqual(first.fileno(), second.fileno())
        self.assertEqual(domain.opened, [(0, 0), (0, 0)])
        self.assertEqual(lease.call_count, 4)
        lease.assert_called_with(*self.selection)

    def test_changed_display_or_domain_is_refused_before_libvirt_is_asked(self):
        for domain in (
            FakeDomain(xml=VNC_XML),
            FakeDomain(xml="<domain><devices><graphics type='rdp'/><graphics type='spice'/></devices></domain>"),
            FakeDomain(xml="<domain><devices><graphics type='spice'/><graphics type='spice'/></devices></domain>"),
            FakeDomain(uuid=OTHER_UUID),
            FakeDomain(active=False),
        ):
            broker, _ = self.broker(domain)
            before = open_descriptors()
            with self.subTest(xml=domain.xml, uuid=domain.uuid, active=domain.active):
                with mock.patch.object(viewer, "verify_lease"), self.assertRaises(RuntimeError):
                    broker.grant()
                self.assertEqual(domain.opened, [])
                self.assertEqual(open_descriptors(), before)

    def test_lease_loss_before_or_after_libvirt_opens_nothing(self):
        for failing_call in (1, 2):
            broker, domain = self.broker()
            calls = []

            def lease(*selection):
                calls.append(selection)
                if len(calls) == failing_call:
                    raise RuntimeError("lease lost")

            before = open_descriptors()
            with self.subTest(failing_call=failing_call):
                with mock.patch.object(viewer, "verify_lease", side_effect=lease), self.assertRaises(RuntimeError):
                    broker.grant()
                self.assertEqual(len(domain.opened), failing_call - 1)
                self.assertEqual(broker.granted, 0)
                self.assertEqual(open_descriptors(), before)

    def test_libvirt_errors_close_both_ends(self):
        broker, _ = self.broker(FakeDomain(open_error=OSError("refused")))
        before = open_descriptors()
        with mock.patch.object(viewer, "verify_lease"), self.assertRaises(OSError):
            broker.grant()
        self.assertEqual(open_descriptors(), before)

    def test_channel_count_is_limited(self):
        broker, _ = self.broker(limit=1)
        with mock.patch.object(viewer, "verify_lease"):
            broker.grant().close()
            with self.assertRaises(RuntimeError):
                broker.grant()


class ControlChannelTests(unittest.TestCase):
    def setUp(self):
        self.parent, self.child = socket.socketpair(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        self.addCleanup(self.parent.close)
        self.addCleanup(self.child.close)

    def request_in_thread(self, timeout=5):
        outcome = {}

        def run():
            try:
                outcome["fd"] = graphics.receive_channel_fd(self.child, timeout=timeout)
            except BaseException as error:
                outcome["error"] = error

        thread = threading.Thread(target=run)
        thread.start()
        self.addCleanup(thread.join)
        return outcome, thread

    def test_viewer_receives_one_working_connection(self):
        outcome, thread = self.request_in_thread()
        broker = viewer.SpiceBroker(FakeDomain(), UUID, 0, ("vm-one", UUID, EXECUTION))
        with mock.patch.object(viewer, "verify_lease"):
            self.assertTrue(viewer.serve_spice_request(self.parent, broker))
        thread.join()
        with socket.socket(fileno=outcome["fd"]) as received:
            self.assertEqual(received.recv(16), b"display")

    def test_denied_grant_reaches_the_viewer_as_an_error_without_a_descriptor(self):
        outcome, thread = self.request_in_thread()
        broker = viewer.SpiceBroker(FakeDomain(), UUID, 0, ("vm-one", UUID, EXECUTION))
        before = open_descriptors()
        with mock.patch.object(viewer, "verify_lease", side_effect=RuntimeError("lease lost")):
            with self.assertRaises(RuntimeError):
                viewer.serve_spice_request(self.parent, broker)
        thread.join()
        self.assertIsInstance(outcome["error"], RuntimeError)
        self.assertNotIn("fd", outcome)
        self.assertEqual(open_descriptors(), before)

    def test_unknown_request_is_refused(self):
        self.child.send(b"vm-two")
        broker = viewer.SpiceBroker(FakeDomain(), UUID, 0, ("vm-one", UUID, EXECUTION))
        with self.assertRaises(RuntimeError):
            viewer.serve_spice_request(self.parent, broker)
        self.assertEqual(self.child.recv(16), b"refused")

    def test_closed_viewer_ends_serving(self):
        self.child.close()
        broker = viewer.SpiceBroker(FakeDomain(), UUID, 0, ("vm-one", UUID, EXECUTION))
        self.assertFalse(viewer.serve_spice_request(self.parent, broker))

    def reply_with(self, message, descriptors):
        outcome, thread = self.request_in_thread()
        self.assertEqual(self.parent.recv(16), b"open")
        socket.send_fds(self.parent, [message], descriptors) if descriptors else self.parent.send(message)
        thread.join()
        return outcome

    def test_viewer_refuses_bad_replies_and_closes_what_it_received(self):
        first, first_peer = socket.socketpair()
        second, second_peer = socket.socketpair()
        pipe_read, pipe_write = os.pipe()
        self.addCleanup(first_peer.close)
        self.addCleanup(second_peer.close)
        self.addCleanup(os.close, pipe_read)
        self.addCleanup(os.close, pipe_write)
        cases = {
            "no descriptor": (b"ok", []),
            "two descriptors": (b"ok", [first.fileno(), second.fileno()]),
            "not a socket": (b"ok", [pipe_read]),
            "denied with a descriptor": (b"denied", [first.fileno()]),
            "wrong message": (b"xx", [first.fileno()]),
            "datagram socket": (b"ok", None),
        }
        for name, (message, descriptors) in cases.items():
            if name == "datagram socket":
                datagram, datagram_peer = socket.socketpair(socket.AF_UNIX, socket.SOCK_DGRAM)
                self.addCleanup(datagram_peer.close)
                self.addCleanup(datagram.close)
                descriptors = [datagram.fileno()]
            before = open_descriptors()
            with self.subTest(name):
                outcome = self.reply_with(message, descriptors)
                self.assertIsInstance(outcome.get("error"), (RuntimeError, ValueError, OSError))
                self.assertNotIn("fd", outcome)
                self.assertEqual(open_descriptors(), before)
        first.close()
        second.close()

    def test_viewer_gives_up_when_the_parent_is_silent(self):
        with self.assertRaises(OSError):
            graphics.receive_channel_fd(self.child, timeout=0.1)


class HandoffTests(unittest.TestCase):
    def serve_one(self, control):
        control.recv(16)
        left, right = socket.socketpair()
        socket.send_fds(control, [b"ok"], [left.fileno()])
        left.close()
        self.addCleanup(right.close)

    def pair(self):
        parent, child = socket.socketpair(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        self.addCleanup(parent.close)
        self.addCleanup(child.close)
        return parent, child

    def test_accepted_descriptor_belongs_to_the_toolkit(self):
        parent, child = self.pair()
        taken = []
        thread = threading.Thread(target=self.serve_one, args=(parent,))
        thread.start()
        graphics.provide_channel_fd(child, lambda fd: taken.append(fd) or True)
        thread.join()
        os.fstat(taken[0])
        os.close(taken[0])

    def test_toolkit_exception_closes_the_descriptor(self):
        parent, child = self.pair()
        taken = []

        def failing(fd):
            taken.append(fd)
            raise TypeError("bad descriptor")

        thread = threading.Thread(target=self.serve_one, args=(parent,))
        thread.start()
        with self.assertRaises(TypeError):
            graphics.provide_channel_fd(child, failing)
        thread.join()
        with self.assertRaises(OSError):
            os.fstat(taken[0])

    def test_toolkit_refusal_is_an_error(self):
        parent, child = self.pair()
        taken = []
        thread = threading.Thread(target=self.serve_one, args=(parent,))
        thread.start()
        with self.assertRaises(RuntimeError):
            graphics.provide_channel_fd(child, lambda fd: taken.append(fd) and False)
        thread.join()
        os.close(taken[0])


class SuperviseTests(unittest.TestCase):
    class Viewer:
        def __init__(self, polls=(None,), exit_code=3):
            self.polls = list(polls)
            self.exit_code = exit_code

        def poll(self):
            return self.polls.pop(0) if len(self.polls) > 1 else self.polls[0]

        def wait(self, timeout=None):
            return self.exit_code

    def test_viewer_exit_is_its_status(self):
        parent, child = socket.socketpair(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        self.addCleanup(parent.close)
        self.addCleanup(child.close)
        self.assertEqual(viewer.supervise_spice(self.Viewer((None, 5)), parent, None, ()), 5)

    def test_closed_request_channel_waits_for_the_viewer(self):
        parent, child = socket.socketpair(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        self.addCleanup(parent.close)
        child.close()
        self.assertEqual(viewer.supervise_spice(self.Viewer(), parent, None, ()), 3)

    def test_lease_is_rechecked_and_loss_stops_supervision(self):
        parent, child = socket.socketpair(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        self.addCleanup(parent.close)
        self.addCleanup(child.close)
        ticks = iter(range(0, 100, 10))
        with mock.patch.object(viewer, "verify_lease", side_effect=RuntimeError("lease lost")) as lease:
            with self.assertRaises(RuntimeError):
                viewer.supervise_spice(
                    self.Viewer(), parent, None, ("vm-one", UUID, EXECUTION), interval=5, clock=lambda: next(ticks),
                )
        lease.assert_called_once_with("vm-one", UUID, EXECUTION)


class SpiceChannelPolicyTests(unittest.TestCase):
    def test_only_display_cursor_main_and_playback_are_allowed_by_default(self):
        self.assertEqual(graphics.SPICE_ALLOWED_CHANNEL_TYPES, frozenset({1, 2, 4, 5}))
        self.assertNotIn(3, graphics.SPICE_ALLOWED_CHANNEL_TYPES)  # input
        self.assertNotIn(6, graphics.SPICE_ALLOWED_CHANNEL_TYPES)  # microphone
        self.assertEqual(graphics.allowed_channel_types(False), frozenset({1, 2, 4, 5}))

    def test_the_record_channel_is_added_only_for_the_microphone_grant(self):
        allowed = graphics.allowed_channel_types(True)
        self.assertEqual(allowed, frozenset({1, 2, 4, 5, 6}))
        self.assertNotIn(3, allowed)  # input stays refused


DUPLEX_SPICE_XML = (
    "<domain><devices><graphics type='spice'/><audio id='1' type='spice'/>"
    "<sound model='ich9'><codec type='duplex'/><audio id='1'/></sound></devices></domain>"
)


class SpiceMicrophoneTests(unittest.TestCase):
    def test_only_a_duplex_codec_on_spice_audio_grants_the_microphone(self):
        self.assertTrue(viewer.spice_microphone(DUPLEX_SPICE_XML))
        refused = [
            SPICE_XML,
            DUPLEX_SPICE_XML.replace("duplex", "output"),
            DUPLEX_SPICE_XML.replace("type='spice'/><sound", "type='pipewire'/><sound"),
            DUPLEX_SPICE_XML.replace("<audio id='1'/></sound>", "<audio id='2'/></sound>"),
            "<domain/>",
        ]
        for xml in refused:
            with self.subTest(xml=xml):
                self.assertFalse(viewer.spice_microphone(xml))

    def test_a_grant_is_refused_when_the_microphone_setting_changed(self):
        domain = FakeDomain(xml=DUPLEX_SPICE_XML)
        with mock.patch.object(viewer, "verify_lease"):
            broker = viewer.SpiceBroker(domain, UUID, 0, ("vm-one", UUID, EXECUTION), microphone=True)
            broker.grant().close()
            domain.xml = DUPLEX_SPICE_XML.replace("duplex", "output")
            with self.assertRaises(RuntimeError):
                broker.grant()
            silent = viewer.SpiceBroker(FakeDomain(xml=DUPLEX_SPICE_XML), UUID, 0, ("vm-one", UUID, EXECUTION))
            with self.assertRaises(RuntimeError):
                silent.grant()


if __name__ == "__main__":
    unittest.main()
