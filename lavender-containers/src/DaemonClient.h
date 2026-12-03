#pragma once

#include <QJsonObject>
#include <QObject>
#include <QString>
#include <functional>

/// One request line, one reply line, one connection: the daemon's own protocol (declared as @proto=2).
class DaemonClient : public QObject
{
    Q_OBJECT
public:
    /// `error` is empty on success. A reply that is only {"error": "..."} is delivered as an error.
    using Callback = std::function<void(const QJsonObject &reply, const QString &error)>;

    explicit DaemonClient(QObject *parent = nullptr);

    QString socketPath() const;
    void setSocketPath(const QString &path);
    static QString defaultSocketPath();

    void request(const QString &command, Callback callback, int timeoutMs = 15000);

private:
    QString m_path;
};
