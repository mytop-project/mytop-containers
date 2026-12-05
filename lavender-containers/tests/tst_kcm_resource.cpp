#include <QFile>
#include <QLibrary>
#include <QTest>

// System Settings looks for the page at the embedded path :/kcm/<id>/main.qml. Loading the plugin must provide it.
class TestKcmResource : public QObject
{
    Q_OBJECT
private Q_SLOTS:
    void loadingThePluginEmbedsThePage()
    {
        QVERIFY(!QFile::exists(QStringLiteral(":/kcm/kcm_lavender_containers/main.qml")));
        QLibrary library(QStringLiteral(KCM_PLUGIN_PATH));
        QVERIFY2(library.load(), qPrintable(library.errorString()));
        QFile page(QStringLiteral(":/kcm/kcm_lavender_containers/main.qml"));
        QVERIFY(page.open(QIODevice::ReadOnly));
        QVERIFY(page.readAll().contains("KCM.AbstractKCM"));
    }
};

QTEST_GUILESS_MAIN(TestKcmResource)
#include "tst_kcm_resource.moc"
