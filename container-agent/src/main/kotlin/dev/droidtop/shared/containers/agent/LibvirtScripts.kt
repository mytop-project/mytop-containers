package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CompartmentBackend
import dev.droidtop.shared.containers.engine.LibvirtConnection

/**
 * Every embedded libvirt script is written against the user session and checks that the connection it got really is that
 * URI. Binding one to another connection rewrites that URI everywhere in it, the open and the check alike, so a script
 * bound to `qemu:///system` still refuses any other connection. Nothing is run with sudo: libvirt's own authorization
 * (polkit or the socket's group) decides whether the desktop user may open the system connection, and an
 * authorization failure comes back as the script's error.
 */
internal fun libvirtScript(script: String, connection: LibvirtConnection): String =
    if (connection == LibvirtConnection.SESSION) script else script.replace(LibvirtConnection.SESSION.uri, connection.uri)

internal fun libvirtScript(script: String, backend: CompartmentBackend): String =
    libvirtScript(script, backend.libvirtConnection ?: error("$backend is not a libvirt backend"))

/** What to tell the person when a connection will not open, per connection. */
internal fun libvirtConnectionHint(connection: LibvirtConnection): String = when (connection) {
    LibvirtConnection.SESSION -> "Check that python3-libvirt is installed and the service user can open qemu:///session."
    LibvirtConnection.SYSTEM ->
        "Check that python3-libvirt is installed and that libvirt's own authorization lets this user open qemu:///system " +
            "(polkit, or membership of the group that owns /run/libvirt/libvirt-sock). Nothing is run as root for you."
}
