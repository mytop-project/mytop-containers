#pragma once

#include <QJsonObject>
#include <QObject>
#include <QString>
#include <functional>

/// One request, one reply, one connection, in the daemon's framed mode (protocol 3: `\0RV3`, then a frame with a length and
/// an id). Its replies are those of protocol 2, and it carries requests longer than a line may be.
class DaemonClient : public QObject
{
    Q_OBJECT
public:
    /// `error` is empty on success. A reply that is only {"error": "..."} is delivered as an error.
    using Callback = std::function<void(const QJsonObject &reply, const QString &error)>;

    explicit DaemonClient(QObject *parent = nullptr);
    /// Requests still open are dropped without calling back: their owner is going away too.
    ~DaemonClient() override;

    QString socketPath() const;
    void setSocketPath(const QString &path);
    static QString defaultSocketPath();

    /// The message for a missing or refused socket: the service is not running, as opposed to running and failing.
    static QString notRunningMessage();

    void request(const QString &command, Callback callback, int timeoutMs = 15000);

    /// A command-line verb as a daemon operation: the verb, then its arguments as a JSON array of strings. The reply is
    /// the JSON the command-line client would print.
    void verb(const QStringList &arguments, Callback callback, int timeoutMs = 600000);

    /// The message a request gets when the daemon does not let this program change environments.
    static QString permissionDeniedMessage();

Q_SIGNALS:
    /// The daemon refused `command` because this program is not trusted to change environments: only the Environment
    /// Manager window is.
    void permissionDenied(const QString &command);

private:
    QString m_path;
};
