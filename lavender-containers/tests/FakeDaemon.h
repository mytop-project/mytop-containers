#pragma once

#include <QHash>
#include <QJsonArray>
#include <QJsonObject>
#include <QLocalServer>
#include <QObject>
#include <QStringList>
#include <QTemporaryDir>

class QLocalSocket;

/// Speaks the container daemon's line protocol over a Unix socket, with the reply shapes the real daemon produces
/// (see DesktopApi.kt, DesktopEvents.kt, IsolationPanel.kt). Runs headless: no Podman, libvirt or Lavender session.
class FakeDaemon : public QObject
{
    Q_OBJECT
public:
    explicit FakeDaemon(QObject *parent = nullptr);

    QString socketPath() const;
    /// Every request line received, protocol declaration included.
    QStringList requests;
    /// When false the daemon refuses every connection's reply by closing it.
    bool answering = true;
    /// Lifecycle requests for this workload fail with a daemon-recorded failure event.
    QString failingId;
    /// Lifecycle requests for this workload report success but change nothing.
    QString stuckId;
    /// When set, compartment-force-stop answers failed with this reason and changes nothing.
    QString forceStopFails;
    /// When set, a VM stop answers failed with this reason (as when the guest ignores the request).
    QString vmStopFails;
    /// Override the instance or refuse a VM configuration report to exercise stale/unsupported responses.
    QString vmConfigInstanceOverride;
    bool vmConfigUnavailable = false;
    /// What the host probe says about /dev/kvm, and whether libvirt lists aarch64 as emulated only.
    bool kvmAvailable = true;
    QStringList missingStackTools;
    QString distributionId = QStringLiteral("fedora");
    bool imageBased = false;
    /// Whether the host has virtiofsd (shared folders and the whole home folder) and a QEMU bridge helper (host services networking).
    bool virtiofsAvailable = false;
    bool bridgeHelperAvailable = false;
    /// Camera and USB device nodes the fake probe lists as openable; empty lists add no device evidence at all.
    QStringList videoNodes;
    QStringList usbNodes;
    /// What the probe says each camera node belongs to ({videoNode, usbNode?, product?, alsoCarries?, reason?}), as the real report's `cameras`.
    QJsonArray cameras;
    /// Whether this daemon knows `compartment-enter` and `providers` (tracker #994 3.1 and 3.2); false is an older one.
    bool enterSupported = true;
    bool providersSupported = true;
    /// The Distrobox record's status in the providers report.
    QString distroboxStatus = QStringLiteral("NOT_INSTALLED");
    /// What libvirt's domain capabilities say, for the form's evidence: all true by default.
    bool arm64HasSpice = true;
    bool x86HasTpm = true;
    bool x86HasUefi = true;
    // The system connection: "AVAILABLE" answers libvirt-capabilities-system with a SYSTEM report; anything else is refused with systemDenied.
    QString systemStatus = QStringLiteral("UNREACHABLE");
    QString systemDenied = QStringLiteral("Authorization failed: access denied by policy");
    bool domainCapabilitiesKnown = true;
    /// What reload-inventory lists as enrolled: {id, runtime:{instanceId}} objects.
    QJsonArray enrolled;
    /// When set, reload-inventory answers with a rejection carrying this reason.
    QString reloadRejects;
    QJsonObject workload(const QString &id, const QString &name, const QString &kind, const QString &instance, const QString &state, bool exportable = false) const;
    void enroll(const QString &id, const QString &instanceId);
    void addWorkload(const QJsonObject &workload);

    /// What a VM does when asked to stop: "shutoff" powers off at once, "ignore" is a guest that ignores the request.
    QString vmStopBehavior = QStringLiteral("shutoff");
    void removeWorkload(const QString &id);
    void replaceInstance(const QString &id, const QString &instanceId);
    void setState(const QString &id, const QString &state);

    /// When set (PERMISSION_DENIED, say), every framed request that would change something is answered with this error code,
    /// as the real daemon answers a program that is not on its trust list.
    QString framedRefusal;
    /// What a command-line verb sent as a daemon operation (`VERB [args]`) answers, by verb.
    QHash<QString, QJsonObject> verbReplies;

private:
    void handle(QLocalSocket *socket, const QString &line);
    void send(QLocalSocket *socket, const QJsonObject &reply);
    QJsonArray actionsFor(const QString &state, const QString &kind = QString()) const;
    QJsonArray baseActionsFor(const QString &state) const;
    void addEvent(const QString &id, const QString &name, const QString &kind, const QString &from, const QString &to, const QString &message);

    QTemporaryDir m_dir;
    QLocalServer m_server;
    QJsonArray m_workloads;
    QJsonArray m_events;
    int m_seq = 0;
};
