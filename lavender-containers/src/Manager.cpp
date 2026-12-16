#include <QGuiApplication>
#include <QQmlApplicationEngine>
#include <QIcon>

int main(int argc, char **argv)
{
    QGuiApplication app(argc, argv);
    app.setOrganizationName(QStringLiteral("Onii Mediaworks"));
    app.setOrganizationDomain(QStringLiteral("oniimediaworks.com"));
    app.setApplicationName(QStringLiteral("rainbow-environment-manager"));
    app.setApplicationDisplayName(QStringLiteral("Rainbow Environment Manager"));
    app.setDesktopFileName(QStringLiteral("mytop-containers"));
    app.setWindowIcon(QIcon::fromTheme(QStringLiteral("rainbow-environment-manager")));

    QQmlApplicationEngine engine;
    engine.addImportPath(QStringLiteral(LAVENDER_QML_DIR));
    engine.load(QUrl(QStringLiteral("qrc:/manager/Manager.qml")));
    if (engine.rootObjects().isEmpty()) {
        qCritical("Unable to load the Lavender Environment Manager window.");
        return 1;
    }
    return app.exec();
}
