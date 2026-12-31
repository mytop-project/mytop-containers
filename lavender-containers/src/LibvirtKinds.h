#pragma once

#include <QLatin1String>
#include <QString>

/// The daemon's two libvirt kinds are two different trust levels, never one: LIBVIRT_QEMU_SESSION is the user's own
/// daemon, LIBVIRT_QEMU_SYSTEM is the root daemon reached with the user's own libvirt authorization. Every place that
/// means "is a VM" asks here, so neither kind is forgotten, and nothing maps one to the other.
namespace LibvirtKinds
{
inline bool isSession(const QString &kind) { return kind == QLatin1String("LIBVIRT_QEMU_SESSION"); }
inline bool isSystem(const QString &kind) { return kind == QLatin1String("LIBVIRT_QEMU_SYSTEM"); }
inline bool isVm(const QString &kind) { return isSession(kind) || isSystem(kind); }

/// The libvirt URI a kind lives on; empty for a kind that is not a VM.
inline QString uri(const QString &kind)
{
    return isSystem(kind) ? QStringLiteral("qemu:///system") : isSession(kind) ? QStringLiteral("qemu:///session") : QString();
}

/// The daemon kind a provider id creates on; empty for a provider that does not create VMs.
inline QString kindForProvider(const QString &providerId)
{
    return providerId == QLatin1String("libvirt-system") ? QStringLiteral("LIBVIRT_QEMU_SYSTEM")
         : providerId == QLatin1String("libvirt-session") ? QStringLiteral("LIBVIRT_QEMU_SESSION") : QString();
}

/// The kind a staged VM spec asks for: its "connection" field. A missing field is the session, as every spec written
/// before the system connection existed; an unknown word is not a kind at all (empty), never quietly the session.
inline QString kindForConnection(const QString &connection)
{
    if (connection.isEmpty() || connection == QLatin1String("SESSION")) return QStringLiteral("LIBVIRT_QEMU_SESSION");
    if (connection == QLatin1String("SYSTEM")) return QStringLiteral("LIBVIRT_QEMU_SYSTEM");
    return QString();
}
} // namespace LibvirtKinds
