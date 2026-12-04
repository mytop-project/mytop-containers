#pragma once

#include "DaemonClient.h"
#include "WorkloadModel.h"

#include <QObject>
#include <QTimer>
#include <QVariantMap>

/// What the applet and the settings module share: workloads, actions, events as notifications, isolation, spec checks.
/// Everything shown is what the daemon said; this class adds no claims of its own.
class ContainersController : public QObject
{
    Q_OBJECT
    Q_PROPERTY(WorkloadModel *model READ model CONSTANT)
    Q_PROPERTY(bool connected READ connected NOTIFY connectedChanged)
    Q_PROPERTY(QString error READ error NOTIFY errorChanged)
    Q_PROPERTY(int runningCount READ runningCount NOTIFY runningCountChanged)
    Q_PROPERTY(QString socketPath READ socketPath WRITE setSocketPath NOTIFY socketPathChanged)
    Q_PROPERTY(int pollIntervalMs READ pollIntervalMs WRITE setPollIntervalMs NOTIFY pollIntervalChanged)
    Q_PROPERTY(QVariantMap isolation READ isolation NOTIFY isolationChanged)
    Q_PROPERTY(QVariantMap validation READ validation NOTIFY validationChanged)
public:
    explicit ContainersController(QObject *parent = nullptr);

    WorkloadModel *model() const;
    bool connected() const;
    QString error() const;
    int runningCount() const;
    QString socketPath() const;
    void setSocketPath(const QString &path);
    int pollIntervalMs() const;
    void setPollIntervalMs(int interval);
    QVariantMap isolation() const;
    QVariantMap validation() const;

    Q_INVOKABLE void startPolling();
    Q_INVOKABLE void stopPolling();
    Q_INVOKABLE void refresh();
    /// action is one of start, stop, pause, resume. Refused here when the last snapshot did not offer it.
    Q_INVOKABLE void perform(const QString &id, const QString &action);
    Q_INVOKABLE void loadIsolation(const QString &id);
    /// Writes the spec where the daemon reads staged specs, then asks the daemon to validate it. kind is vm or container.
    Q_INVOKABLE bool validateSpec(const QString &kind, const QString &name, const QString &specJson);

Q_SIGNALS:
    void connectedChanged();
    void errorChanged();
    void runningCountChanged();
    void socketPathChanged();
    void pollIntervalChanged();
    void isolationChanged();
    void validationChanged();
    void notification(const QString &title, const QString &body, bool isError);

private:
    void setConnected(bool connected, const QString &error);
    void handleEvents(const QJsonArray &events);
    static QString stagingDirectory();

    DaemonClient m_client;
    WorkloadModel m_model;
    QTimer m_timer;
    bool m_connected = false;
    bool m_refreshing = false;
    QString m_error;
    qint64 m_cursor = -1;
    int m_running = 0;
    QVariantMap m_isolation;
    QVariantMap m_validation;
};
