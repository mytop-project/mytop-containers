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
    Q_PROPERTY(bool serviceDown READ serviceDown NOTIFY errorChanged)
    Q_PROPERTY(QString lastResult READ lastResult NOTIFY lastResultChanged)
    Q_PROPERTY(bool lastResultIsError READ lastResultIsError NOTIFY lastResultChanged)
    Q_PROPERTY(QString viewerCommand READ viewerCommand WRITE setViewerCommand NOTIFY viewerCommandChanged)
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
    bool serviceDown() const;
    QString lastResult() const;
    bool lastResultIsError() const;
    /// The viewer helper to run. Empty means `mytop-view-compartment` from PATH.
    QString viewerCommand() const;
    void setViewerCommand(const QString &command);
    QVariantMap isolation() const;
    QVariantMap validation() const;

    Q_INVOKABLE void startPolling();
    Q_INVOKABLE void stopPolling();
    Q_INVOKABLE void refresh();
    /// action is one of start, stop, pause, resume. Refused here when the last snapshot did not offer it.
    Q_INVOKABLE void perform(const QString &id, const QString &action);
    /// which is display or console. Only a running virtual machine has either; the reason is reported when it cannot open.
    Q_INVOKABLE void openViewer(const QString &id, const QString &which);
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
    void lastResultChanged();
    void viewerCommandChanged();
    void validationChanged();
    void notification(const QString &title, const QString &body, bool isError);

private:
    void setConnected(bool connected, const QString &error);
    void setResult(const QString &text, bool isError);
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
    QString m_lastResult;
    bool m_lastResultIsError = false;
    QString m_viewerCommand;
    QVariantMap m_isolation;
    QVariantMap m_validation;
};
