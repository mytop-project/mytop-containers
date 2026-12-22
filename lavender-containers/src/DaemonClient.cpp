#include "DaemonClient.h"

#include <QByteArray>
#include <QFileInfo>
#include <QJsonDocument>
#include <QLocalSocket>
#include <QTimer>
#include <memory>

namespace
{
constexpr int MaxReplyBytes = 1024 * 1024;
}

DaemonClient::DaemonClient(QObject *parent)
    : QObject(parent)
    , m_path(defaultSocketPath())
{
}

QString DaemonClient::defaultSocketPath()
{
    const QByteArray runtime = qgetenv("XDG_RUNTIME_DIR");
    const QString base = QString::fromUtf8(runtime);
    const QString current = base + QStringLiteral("/rainbow-virtd/agent.sock");
    // A daemon that predates the rename still listens at the old path (the new daemon keeps it as a symlink for one release).
    const QString legacy = base + QStringLiteral("/mytop-container-agent/agent.sock");
    if (!QFileInfo::exists(current) && QFileInfo::exists(legacy)) {
        return legacy;
    }
    return current;
}

DaemonClient::~DaemonClient()
{
    // Destroying a connected socket aborts it, which would emit `disconnected` and run the request's callback inside the
    // owner's destructor. Cut every child's connections first.
    for (QObject *child : children()) {
        child->disconnect();
    }
}

QString DaemonClient::socketPath() const
{
    return m_path;
}

void DaemonClient::setSocketPath(const QString &path)
{
    m_path = path;
}

QString DaemonClient::notRunningMessage()
{
    return QStringLiteral("The environments service is not running. Start it with: systemctl --user start rainbow-virtd");
}

void DaemonClient::request(const QString &command, Callback callback, int timeoutMs)
{
    auto *socket = new QLocalSocket(this);
    auto *timer = new QTimer(socket);
    timer->setSingleShot(true);
    auto done = std::make_shared<bool>(false);
    auto buffer = std::make_shared<QByteArray>();

    auto finish = [socket, callback, done](const QJsonObject &reply, const QString &error) {
        if (*done) {
            return;
        }
        *done = true;
        socket->disconnect();
        socket->abort();
        socket->deleteLater();
        callback(reply, error);
    };
    auto parse = [finish](const QByteArray &line) {
        QJsonParseError parseError;
        const QJsonDocument document = QJsonDocument::fromJson(line, &parseError);
        if (parseError.error != QJsonParseError::NoError || !document.isObject()) {
            finish({}, QStringLiteral("The environments service sent a reply this desktop cannot read."));
            return;
        }
        const QJsonObject object = document.object();
        if (object.size() == 1 && object.contains(QStringLiteral("error"))) {
            finish({}, object.value(QStringLiteral("error")).toString());
            return;
        }
        finish(object, QString());
    };

    connect(socket, &QLocalSocket::connected, socket, [socket, command]() {
        socket->write((QStringLiteral("@proto=2 ") + command + QLatin1Char('\n')).toUtf8());
    });
    connect(socket, &QLocalSocket::readyRead, socket, [socket, buffer, finish, parse]() {
        buffer->append(socket->readAll());
        const int newline = buffer->indexOf('\n');
        if (newline >= 0) {
            parse(buffer->left(newline));
        } else if (buffer->size() > MaxReplyBytes) {
            finish({}, QStringLiteral("The environments service sent an oversized reply."));
        }
    });
    connect(socket, &QLocalSocket::disconnected, socket, [buffer, finish, parse]() {
        if (buffer->isEmpty()) {
            finish({}, QStringLiteral("The environments service closed the connection without a reply."));
        } else {
            parse(*buffer);
        }
    });
    connect(socket, &QLocalSocket::errorOccurred, socket, [socket, finish](QLocalSocket::LocalSocketError code) {
        if (code == QLocalSocket::ServerNotFoundError || code == QLocalSocket::ConnectionRefusedError) {
            finish({}, notRunningMessage());
            return;
        }
        finish({}, QStringLiteral("The environments service is not reachable: ") + socket->errorString());
    });
    connect(timer, &QTimer::timeout, socket, [finish]() {
        finish({}, QStringLiteral("The environments service did not answer in time."));
    });

    timer->start(timeoutMs);
    socket->connectToServer(m_path);
}
