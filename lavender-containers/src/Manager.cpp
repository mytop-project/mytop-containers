#include <QCommandLineParser>
#include <QDBusArgument>
#include <QDBusConnection>
#include <QDBusMessage>
#include <QDBusMetaType>
#include <QDBusVariant>
#include <QFile>
#include <QGuiApplication>
#include <QIcon>
#include <QJsonDocument>
#include <QJsonObject>
#include <QLocalServer>
#include <QLocalSocket>
#include <QStandardPaths>
#include <QQmlApplicationEngine>
#include <QQuickWindow>
#include <QSettings>
#include <QTextStream>

#include <sys/prctl.h>
#include <unistd.h>

// The daemon trusts this window to change environments only when it is the packaged program, runs in its own user scope
// and is not dumpable (tracker #1037; the rule is rainbow-virt-daemon's packaging/trust.conf).
namespace
{
const QString TrustedScope = QStringLiteral("rainbow-environment-manager.scope");

struct UnitProperty {
    QString name;
    QDBusVariant value;
};
struct AuxUnit {
    QString name;
    QList<UnitProperty> properties;
};
}
Q_DECLARE_METATYPE(UnitProperty)
Q_DECLARE_METATYPE(AuxUnit)

namespace
{
QDBusArgument &operator<<(QDBusArgument &argument, const UnitProperty &property)
{
    argument.beginStructure();
    argument << property.name << property.value;
    argument.endStructure();
    return argument;
}
const QDBusArgument &operator>>(const QDBusArgument &argument, UnitProperty &property)
{
    argument.beginStructure();
    argument >> property.name >> property.value;
    argument.endStructure();
    return argument;
}
QDBusArgument &operator<<(QDBusArgument &argument, const AuxUnit &unit)
{
    argument.beginStructure();
    argument << unit.name << unit.properties;
    argument.endStructure();
    return argument;
}
const QDBusArgument &operator>>(const QDBusArgument &argument, AuxUnit &unit)
{
    argument.beginStructure();
    argument >> unit.name >> unit.properties;
    argument.endStructure();
    return argument;
}

bool inTrustedScope()
{
    QFile cgroup(QStringLiteral("/proc/self/cgroup"));
    if (!cgroup.open(QIODevice::ReadOnly)) {
        return false;
    }
    for (const QByteArray &line : cgroup.readAll().split('\n')) {
        if (line.startsWith("0::")) {
            return line.trimmed().endsWith("/app.slice/" + TrustedScope.toUtf8());
        }
    }
    return false;
}

// Moves this process into its own scope, as `systemd-run --user --scope` would, through the user manager on the session
// bus. Nothing else depends on it: without a user manager the window still works, and the daemon lets it read only.
void enterTrustedScope()
{
    if (inTrustedScope()) {
        return;
    }
    qDBusRegisterMetaType<QList<uint>>();
    qDBusRegisterMetaType<UnitProperty>();
    qDBusRegisterMetaType<QList<UnitProperty>>();
    qDBusRegisterMetaType<AuxUnit>();
    qDBusRegisterMetaType<QList<AuxUnit>>();
    QDBusMessage call = QDBusMessage::createMethodCall(QStringLiteral("org.freedesktop.systemd1"), QStringLiteral("/org/freedesktop/systemd1"),
                                                       QStringLiteral("org.freedesktop.systemd1.Manager"), QStringLiteral("StartTransientUnit"));
    const QList<UnitProperty> properties{
        {QStringLiteral("PIDs"), QDBusVariant(QVariant::fromValue(QList<uint>{uint(getpid())}))},
        {QStringLiteral("Slice"), QDBusVariant(QStringLiteral("app.slice"))},
        {QStringLiteral("CollectMode"), QDBusVariant(QStringLiteral("inactive-or-failed"))},
        {QStringLiteral("Description"), QDBusVariant(QStringLiteral("Rainbow Environment Manager"))},
    };
    call << TrustedScope << QStringLiteral("fail") << QVariant::fromValue(properties) << QVariant::fromValue(QList<AuxUnit>{});
    const QDBusMessage reply = QDBusConnection::sessionBus().call(call, QDBus::Block, 5000);
    if (reply.type() == QDBusMessage::ErrorMessage) {
        qWarning("The Environment Manager could not start in its own scope, so the environments service lets it read only: %s",
                 qPrintable(reply.errorMessage()));
        return;
    }
    // The job moves the process; wait briefly until it has.
    for (int i = 0; i < 50 && !inTrustedScope(); ++i) {
        usleep(20000);
    }
}
}

// The Environment Manager's standalone window (tracker #1008 6.1.4). Only these arguments are accepted:
//   --page <id>  --environment <id>  --section <name>  --create
// Anything else prints usage and exits with status 2.
int main(int argc, char **argv)
{
    // Other programs of this user may not attach to the window or read its memory; the daemon checks for this. A test
    // that inspects the window's process can keep it dumpable: the daemon then lets it read only, so this grants nothing.
    if (qgetenv("RAINBOW_ENVIRONMENT_MANAGER_DUMPABLE") != "1") {
        prctl(PR_SET_DUMPABLE, 0, 0, 0, 0);
    }
    qputenv("RAINBOW_ENVIRONMENT_MANAGER", "1");
    QGuiApplication app(argc, argv);
    app.setOrganizationName(QStringLiteral("Onii Mediaworks"));
    app.setOrganizationDomain(QStringLiteral("oniimediaworks.com"));
    app.setApplicationName(QStringLiteral("rainbow-environment-manager"));
    app.setApplicationDisplayName(QStringLiteral("Environments"));
    app.setDesktopFileName(QStringLiteral("mytop-containers"));
    app.setWindowIcon(QIcon::fromTheme(QStringLiteral("rainbow-environment-manager")));

    // The pages, and the ids of the earlier ten-page window, which still open the page that took their place.
    static const QStringList pages{QStringLiteral("environments"), QStringLiteral("templates"), QStringLiteral("activity"), QStringLiteral("settings")};
    static const QStringList earlierPages{QStringLiteral("services"), QStringLiteral("devices"), QStringLiteral("policy"), QStringLiteral("defaults"),
                                          QStringLiteral("updates"), QStringLiteral("backups"), QStringLiteral("providers")};
    QCommandLineParser parser;
    parser.setApplicationDescription(QStringLiteral("Manage environments: containers, virtual machines and the services they share."));
    parser.addHelpOption();
    const QCommandLineOption pageOption(QStringLiteral("page"), QStringLiteral("Open on a page: %1.").arg(pages.join(QStringLiteral(", "))), QStringLiteral("page"));
    const QCommandLineOption environmentOption(QStringLiteral("environment"), QStringLiteral("Open an environment's page."), QStringLiteral("id"));
    const QCommandLineOption sectionOption(QStringLiteral("section"), QStringLiteral("With --environment: open on a section (overview, network, activity, apps)."), QStringLiteral("section"));
    const QCommandLineOption createOption(QStringLiteral("create"), QStringLiteral("Open the create flow."));
    parser.addOptions({pageOption, environmentOption, sectionOption, createOption});
    if (!parser.parse(app.arguments()) || !parser.positionalArguments().isEmpty()
        || (parser.isSet(pageOption) && !pages.contains(parser.value(pageOption)) && !earlierPages.contains(parser.value(pageOption)))
        || (parser.isSet(sectionOption) && !parser.isSet(environmentOption))) {
        QTextStream(stderr) << parser.helpText();
        return 2;
    }
    if (parser.isSet(QStringLiteral("help"))) {
        parser.showHelp(0);
    }

    // One window only (6.1.4): a second launch hands its arguments to the running one and exits. The socket lives in the
    // user's runtime folder, which only this user can open; it carries page navigation and nothing that acts on environments.
    const QJsonObject handoff{
        {QStringLiteral("page"), parser.value(pageOption)},
        {QStringLiteral("environment"), parser.value(environmentOption)},
        {QStringLiteral("section"), parser.value(sectionOption)},
        {QStringLiteral("create"), parser.isSet(createOption)},
    };
    QString runtime = QStandardPaths::writableLocation(QStandardPaths::RuntimeLocation);
    const QString socketPath = runtime + QStringLiteral("/rainbow-environment-manager.socket");
    {
        QLocalSocket probe;
        probe.connectToServer(socketPath);
        if (probe.waitForConnected(500)) {
            probe.write(QJsonDocument(handoff).toJson(QJsonDocument::Compact) + '\n');
            probe.waitForBytesWritten(1000);
            probe.disconnectFromServer();
            return 0;
        }
    }
    // This is the one window: it becomes the program the daemon trusts.
    enterTrustedScope();
    QLocalServer server;
    server.setSocketOptions(QLocalServer::UserAccessOption);
    QLocalServer::removeServer(socketPath);
    if (!server.listen(socketPath)) {
        qWarning("Another window could not be told apart from this one: %s", qPrintable(server.errorString()));
    }

    QQmlApplicationEngine engine;
    engine.addImportPath(QStringLiteral(LAVENDER_QML_DIR));
    engine.setInitialProperties({
        {QStringLiteral("startPage"), parser.isSet(pageOption) ? parser.value(pageOption) : QStringLiteral("environments")},
        {QStringLiteral("startEnvironment"), parser.value(environmentOption)},
        {QStringLiteral("startSection"), parser.value(sectionOption)},
        {QStringLiteral("startCreate"), parser.isSet(createOption)},
    });
    engine.load(QUrl(QStringLiteral("qrc:/manager/Manager.qml")));
    if (engine.rootObjects().isEmpty()) {
        qCritical("Unable to load the Environment Manager window.");
        return 1;
    }

    // The window remembers its size between runs.
    auto *window = qobject_cast<QQuickWindow *>(engine.rootObjects().constFirst());
    QSettings settings;
    if (window) {
        const QSize size = settings.value(QStringLiteral("window/size")).toSize();
        if (size.isValid() && size.width() >= window->minimumWidth() && size.height() >= window->minimumHeight()) {
            window->resize(size);
        }
        QObject::connect(&app, &QGuiApplication::aboutToQuit, window, [window] {
            QSettings().setValue(QStringLiteral("window/size"), window->size());
        });
    }
    QObject::connect(&server, &QLocalServer::newConnection, &server, [&server, window] {
        while (QLocalSocket *client = server.nextPendingConnection()) {
            QObject::connect(client, &QLocalSocket::disconnected, client, &QObject::deleteLater);
            QObject::connect(client, &QLocalSocket::readyRead, client, [client, window] {
                if (!client->canReadLine()) {
                    return;
                }
                const QJsonObject args = QJsonDocument::fromJson(client->readLine(64 * 1024)).object();
                if (window) {
                    QMetaObject::invokeMethod(window, "handoff", Q_ARG(QVariant, args.value(QStringLiteral("page")).toString()),
                                              Q_ARG(QVariant, args.value(QStringLiteral("environment")).toString()),
                                              Q_ARG(QVariant, args.value(QStringLiteral("section")).toString()),
                                              Q_ARG(QVariant, args.value(QStringLiteral("create")).toBool()));
                }
                client->disconnectFromServer();
            });
        }
    });
    return app.exec();
}
