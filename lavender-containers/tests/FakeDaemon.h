#pragma once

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

    void setState(const QString &id, const QString &state);

private:
    void handle(QLocalSocket *socket, const QString &line);
    QJsonObject workload(const QString &id, const QString &name, const QString &kind, const QString &instance, const QString &state, bool exportable = false) const;
    QJsonArray actionsFor(const QString &state) const;
    void addEvent(const QString &id, const QString &name, const QString &kind, const QString &from, const QString &to, const QString &message);

    QTemporaryDir m_dir;
    QLocalServer m_server;
    QJsonArray m_workloads;
    QJsonArray m_events;
    int m_seq = 0;
};
