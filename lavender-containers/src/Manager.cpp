#include <QCommandLineParser>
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

// The Environment Manager's standalone window (tracker #1008 6.1.4). Only these arguments are accepted:
//   --page <id>  --environment <id>  --section <name>  --create
// Anything else prints usage and exits with status 2.
int main(int argc, char **argv)
{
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
