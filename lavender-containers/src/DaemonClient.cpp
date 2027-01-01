#include "DaemonClient.h"

#include <QByteArray>
#include <QJsonArray>
#include <QtEndian>
#include <QFileInfo>
#include <QJsonDocument>
#include <QLocalSocket>
#include <QTimer>
#include <memory>

namespace
{
// The daemon's framed limits: 256 KiB in, 4 MiB out (api/protocol.md in rainbow-virt-daemon).
constexpr int MaxRequestBytes = 256 * 1024;
constexpr int MaxReplyBytes = 4 * 1024 * 1024;
const QByteArray FramedPreamble("\0RV3", 4);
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

QString DaemonClient::permissionDeniedMessage()
{
    return QStringLiteral("Changes to environments are made in the Environment Manager window.");
}

void DaemonClient::verb(const QStringList &arguments, Callback callback, int timeoutMs)
{
    QString command = arguments.value(0);
    if (arguments.size() > 1) {
        command += QLatin1Char(' ') + QString::fromUtf8(QJsonDocument(QJsonArray::fromStringList(arguments.mid(1))).toJson(QJsonDocument::Compact));
    }
    request(command, std::move(callback), timeoutMs);
}

QString DaemonClient::notRunningMessage()
{
    return QStringLiteral("The environments service is not running. Start it with: systemctl --user start rainbow-virtd");
}

void DaemonClient::request(const QString &command, Callback callback, int timeoutMs)
{
    const QByteArray body = command.toUtf8();
    if (body.size() > MaxRequestBytes) {
        callback({}, QStringLiteral("The request is too long for the environments service."));
        return;
    }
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
    auto parse = [this, finish, command](const QByteArray &payload) {
        QJsonParseError parseError;
        const QJsonDocument document = QJsonDocument::fromJson(payload, &parseError);
        if (parseError.error != QJsonParseError::NoError || !document.isObject()) {
            finish({}, QStringLiteral("The environments service sent a reply this desktop cannot read."));
            return;
        }
        const QJsonObject object = document.object();
        if (object.size() == 1 && object.contains(QStringLiteral("error"))) {
            const QJsonValue error = object.value(QStringLiteral("error"));
            // Framed errors carry a stable code; the line protocol's were plain text.
            if (error.isObject()) {
                const QJsonObject detail = error.toObject();
                if (detail.value(QStringLiteral("code")).toString() == QLatin1String("PERMISSION_DENIED")) {
                    const QString refused = command; // finish() releases this connection
                    finish({}, permissionDeniedMessage());
                    Q_EMIT permissionDenied(refused);
                    return;
                }
                finish({}, detail.value(QStringLiteral("reason")).toString(QStringLiteral("The environments service refused the request.")));
                return;
            }
            finish({}, error.toString());
            return;
        }
        finish(object, QString());
    };

    connect(socket, &QLocalSocket::connected, socket, [socket, body]() {
        QByteArray frame = FramedPreamble;
        char header[8];
        qToBigEndian<quint32>(quint32(body.size()), header);
        qToBigEndian<quint32>(1, header + 4);
        frame.append(header, 8);
        frame.append(body);
        socket->write(frame);
    });
    connect(socket, &QLocalSocket::readyRead, socket, [socket, buffer, finish, parse]() {
        buffer->append(socket->readAll());
        if (buffer->size() < 8) {
            return;
        }
        const quint32 length = qFromBigEndian<quint32>(buffer->constData());
        if (length > quint32(MaxReplyBytes)) {
            finish({}, QStringLiteral("The environments service sent an oversized reply."));
            return;
        }
        if (buffer->size() >= qsizetype(8 + length)) {
            parse(buffer->mid(8, qsizetype(length)));
        }
    });
    connect(socket, &QLocalSocket::disconnected, socket, [finish]() {
        finish({}, QStringLiteral("The environments service closed the connection without a reply."));
    });
    connect(socket, &QLocalSocket::errorOccurred, socket, [socket, finish](QLocalSocket::LocalSocketError code) {
        if (code == QLocalSocket::ServerNotFoundError || code == QLocalSocket::ConnectionRefusedError) {
            finish({}, notRunningMessage());
            return;
        }
        if (code == QLocalSocket::PeerClosedError) {
            finish({}, QStringLiteral("The environments service closed the connection without a reply."));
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
