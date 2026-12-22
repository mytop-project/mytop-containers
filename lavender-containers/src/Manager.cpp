#include <QCommandLineParser>
#include <QGuiApplication>
#include <QIcon>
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

    static const QStringList pages{QStringLiteral("environments"), QStringLiteral("templates"), QStringLiteral("services"), QStringLiteral("devices"),
                                   QStringLiteral("policy"), QStringLiteral("defaults"), QStringLiteral("updates"), QStringLiteral("backups"),
                                   QStringLiteral("activity"), QStringLiteral("providers")};
    QCommandLineParser parser;
    parser.setApplicationDescription(QStringLiteral("Manage environments: containers, virtual machines and the services they share."));
    parser.addHelpOption();
    const QCommandLineOption pageOption(QStringLiteral("page"), QStringLiteral("Open on a page: %1.").arg(pages.join(QStringLiteral(", "))), QStringLiteral("page"));
    const QCommandLineOption environmentOption(QStringLiteral("environment"), QStringLiteral("Open an environment's page."), QStringLiteral("id"));
    const QCommandLineOption sectionOption(QStringLiteral("section"), QStringLiteral("With --environment: open on a section (overview, network, activity, apps)."), QStringLiteral("section"));
    const QCommandLineOption createOption(QStringLiteral("create"), QStringLiteral("Open the create flow."));
    parser.addOptions({pageOption, environmentOption, sectionOption, createOption});
    if (!parser.parse(app.arguments()) || !parser.positionalArguments().isEmpty()
        || (parser.isSet(pageOption) && !pages.contains(parser.value(pageOption)))
        || (parser.isSet(sectionOption) && !parser.isSet(environmentOption))) {
        QTextStream(stderr) << parser.helpText();
        return 2;
    }
    if (parser.isSet(QStringLiteral("help"))) {
        parser.showHelp(0);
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
    return app.exec();
}
