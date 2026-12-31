#include "ContainersController.h"
#include "FakeDaemon.h"
#include "Register.h"
#include "WorkloadFilter.h"
#include "WorkloadModel.h"

#include <QQmlComponent>
#include <QQmlEngine>
#include <QDir>
#include <QJsonDocument>
#include <QJsonObject>
#include <QFile>
#include <QFontMetricsF>
#include <QProcess>
#include <QUuid>
#include <QImage>
#include <QJSValue>
#include <QTemporaryDir>
#include <QQuickItem>
#include <QQuickWindow>
#include <QSignalSpy>
#include <QTest>
#include <cmath>
#include <functional>
#include <QWheelEvent>

class TestViews : public QObject
{
    Q_OBJECT
private:
    static bool waitFor(const std::function<bool()> &condition)
    {
        for (int i = 0; i < 100 && !condition(); ++i) {
            QTest::qWait(50);
        }
        return condition();
    }

    static QObject *create(QQmlEngine &engine, const QByteArray &source, const QVariantMap &properties = {})
    {
        QQmlComponent component(&engine);
        // A different directory from the module's own, so every name must resolve through the registered module.
        component.setData(source, QUrl(QStringLiteral("qrc:/lavender-test/test.qml")));
        for (int i = 0; i < 100 && component.isLoading(); ++i) {
            QTest::qWait(10);
        }
        if (component.isError()) {
            qWarning().noquote() << "QML errors:" << component.errorString();
            return nullptr;
        }
        QObject *object = component.createWithInitialProperties(properties);
        if (!object) {
            qWarning().noquote() << "QML create failed:" << component.errorString();
        }
        return object;
    }

    /// Items only get polished (and ListView only makes its delegates) inside a shown window.
    static void host(QQuickWindow &window, QQuickItem *item)
    {
        window.resize(400, 560);
        item->setParentItem(window.contentItem());
        item->setSize(QSizeF(400, 560));
        window.show();
        QVERIFY(QTest::qWaitForWindowExposed(&window));
    }

    static QVariantMap toMap(const QVariant &value)
    {
        if (value.metaType() == QMetaType::fromType<QJSValue>()) {
            return qvariant_cast<QJSValue>(value).toVariant().toMap();
        }
        return value.toMap();
    }

    static QList<QQuickItem *> allItems(QQuickItem *root, const QString &objectName)
    {
        QList<QQuickItem *> found;
        const auto children = root->childItems();
        for (QQuickItem *child : children) {
            if (child->objectName() == objectName) {
                found.append(child);
            }
            found += allItems(child, objectName);
        }
        return found;
    }

    struct Step {
        QString field;
        QString property;
        QVariant value;
    };

    // A VM form on a controller that has already read the fake host's capabilities.
    struct FormRig {
        FakeDaemon daemon;
        ContainersController controller;
        QQuickWindow window;
        QQmlEngine engine;
        QQuickItem *form = nullptr;
    };

    // WCAG contrast, from the colours the items really use.
    static double luminance(const QColor &c)
    {
        auto channel = [](double v) { return v <= 0.03928 ? v / 12.92 : std::pow((v + 0.055) / 1.055, 2.4); };
        return 0.2126 * channel(c.redF()) + 0.7152 * channel(c.greenF()) + 0.0722 * channel(c.blueF());
    }
    static double contrast(const QColor &a, const QColor &b)
    {
        double hi = luminance(a), lo = luminance(b);
        if (hi < lo) std::swap(hi, lo);
        return (hi + 0.05) / (lo + 0.05);
    }

    // Every Text (a Label, or a CheckBox's label) under `root`, against the opaque Rectangle it sits on. Text inside controls that
    // draw their own opaque background (fields, combos, buttons, list entries) is judged by the style, not here.
    static QList<QQuickItem *> all(QQuickItem *root, const QString &objectName) { return allItems(root, objectName); }

    static QStringList lowContrast(QQuickItem *root, int *scanned)
    {
        QStringList failures;
        static const char *own[] = {"QQuickTextField", "QQuickTextArea", "QQuickComboBox", "QQuickButton", "QQuickItemDelegate", "QQuickTabButton"};
        std::function<void(QQuickItem *)> walk = [&](QQuickItem *item) {
            if (item->inherits("QQuickText")) {
                bool skip = false;
                QQuickItem *background = nullptr;
                for (QQuickItem *up = item->parentItem(); up; up = up->parentItem()) {
                    for (const char *name : own) skip = skip || up->inherits(name);
                    if (!background && up->inherits("QQuickRectangle") && up->property("color").value<QColor>().alpha() == 255) background = up;
                }
                if (!skip && background) {
                    ++*scanned;
                    const QColor text = item->property("color").value<QColor>();
                    const QColor panel = background->property("color").value<QColor>();
                    const double ratio = contrast(text, panel);
                    if (ratio < 4.5) {
                        failures << QStringLiteral("\"%1\" %2 on %3 is %4:1").arg(item->property("text").toString().left(40), text.name(), panel.name()).arg(ratio, 0, 'f', 2);
                    }
                }
            }
            for (QQuickItem *child : item->childItems()) walk(child);
        };
        walk(root);
        return failures;
    }

    // A row's pieces, for the tests of the row's questions.
    struct RowView {
        FakeDaemon daemon;
        ContainersController controller;
        QQuickWindow window;
        QQmlEngine engine;
        QQuickItem *view = nullptr;
    };

    QTemporaryDir m_config;

private Q_SLOTS:
    void initTestCase()
    {
        // The UI mode is stored in the manager's settings file; keep it out of the runner's own.
        QVERIFY(m_config.isValid());
        qputenv("XDG_CONFIG_HOME", m_config.path().toUtf8());
        LavenderContainers::registerTypes();
        // Exercise the real settings page with a stand-in for KDE's outer item on the Qt-only runner.
        qmlRegisterType<QQuickItem>("org.kde.kcmutils", 1, 0, "AbstractKCM");
    }

    void firstRun_data()
    {
        QTest::addColumn<bool>("vm");
        QTest::addColumn<bool>("distrobox");
        QTest::newRow("container") << false << false;
        QTest::newRow("distrobox") << false << true;
        QTest::newRow("vm") << true << false;
    }

    void firstRun()
    {
        QFETCH(bool, vm);
        QFETCH(bool, distrobox);
        const QString backend = vm ? "LIBVIRT_QEMU_SESSION" : "ROOTLESS_PODMAN";
        const QString instance = vm ? QString("01234567-1234-1234-1234-123456789abc") : QString(64, 'c');
        const QString state = vm ? "shutoff" : "exited";
        FakeDaemon daemon;
        daemon.removeWorkload("web");
        daemon.removeWorkload("dev");
        daemon.removeWorkload("win");
        QTemporaryDir dir;
        QFile agent(dir.filePath("agent"));
        QVERIFY(agent.open(QIODevice::WriteOnly));
        agent.write(QString(R"sh(#!/bin/sh
cd "$(dirname "$0")" || exit 1
echo "$@" >> calls
case "$1" in
discover)
    [ "$2" = "%1" ] || exit 1
    if [ ! -f available ]; then echo "Provider unavailable" >&2; exit 1; fi
    if [ ! -f allowed ]; then echo "Permission denied" >&2; exit 1; fi
    echo '{"backend":"%1","workloads":[{"name":"Demo","instanceId":"%2","enrolledCompartmentId":null%4},{"name":"Demo","instanceId":"%2"},{"name":"Other","instanceId":"%3","enrolledCompartmentId":"other"}],"truncated":false}' ;;
enroll)
    [ "$*" = "enroll demo Demo %5 %2" ] || exit 1
    echo '{"compartmentId":"demo","instanceId":"%2","restartRequired":true}' ;;
*) exit 1 ;;
esac
)sh").arg(backend, instance, vm ? QString("aaaaaaaa-1234-1234-1234-123456789abc") : QString(64, 'd'),
          distrobox ? QStringLiteral(R"(,"manager":"distrobox")") : QString(),
          distrobox ? QStringLiteral("INTEGRATED_CONTAINER") : backend).toUtf8());
        agent.close();
        QVERIFY(agent.setPermissions(QFile::ReadOwner | QFile::ExeOwner));

        QQuickWindow window;
        QQmlEngine engine;
        QQmlComponent page(&engine, QUrl::fromLocalFile(QStringLiteral(KCM_PAGE)));
        QVERIFY2(page.isReady(), qPrintable(page.errorString()));
        QScopedPointer<QQuickItem> root(qobject_cast<QQuickItem *>(page.beginCreate(engine.rootContext())));
        QVERIFY(root);
        auto *controller = root->findChild<ContainersController *>();
        QVERIFY(controller);
        controller->setSocketPath(daemon.socketPath());
        controller->setAgentCommand(agent.fileName());
        page.completeCreate();
        host(window, root.data());
        QVERIFY(waitFor([&] { return controller->connected(); }));
        controller->stopPolling();
        auto items = [&](const QString &name) { return allItems(root.data(), name); };
        auto click = [&](const QString &name) {
            QVERIFY2(waitFor([&] {
                auto *item = items(name).value(0);
                return item && item->isVisible() && item->isEnabled() && item->width() > 0;
            }), qPrintable(name));
            QTest::qWait(50);
            auto *item = items(name).first();
            QTest::mouseClick(&window, Qt::LeftButton, {}, item->mapToScene(item->boundingRect().center()).toPoint());
        };
        auto message = [&] { return items("discoveryMessage").first()->property("text").toString(); };
        const QString button = vm ? "discoverSession" : "discoverPodman";
        QVERIFY(items("emptyLabel").first()->isVisible());
        QVERIFY(items("firstRunHelp").first()->isVisible());
        QVERIFY(!items("addExisting").first()->isVisible());
        QVERIFY(!QFile::exists(dir.filePath("calls"))); // no automatic discovery
        // The system connection has its own first-run button and its own tests (tst_controller); nothing runs until a click.
        QVERIFY(!items("findFirstSystem").isEmpty() && items("findFirstSystem").first()->isVisible());
        QVERIFY(!QFile::exists(dir.filePath("calls")));
        click(vm ? "findFirstSession" : "findFirstPodman");
        QVERIFY(waitFor([&] { return items(button).first()->hasActiveFocus(); }));
        QVERIFY(waitFor([&] { return message().contains("unavailable"); }));
        QVERIFY(QFile(dir.filePath("available")).open(QIODevice::WriteOnly));
        click("retryDiscovery");
        QVERIFY(waitFor([&] { return message().contains("Permission denied"); }));
        QVERIFY(QFile(dir.filePath("allowed")).open(QIODevice::WriteOnly));
        click("retryDiscovery");
        QVERIFY(waitFor([&] { return items("enrollExisting").size() == 1; }));
        daemon.reloadRejects = "Inventory busy";
        click("enrollExisting");
        controller->enrollExisting(instance);
        QVERIFY(waitFor([&] { return message().contains("Inventory busy"); }));
        QCOMPARE(controller->model()->count(), 0);
        daemon.reloadRejects.clear();
        daemon.enroll("demo", instance);
        daemon.addWorkload(daemon.workload("demo", "Demo", backend, instance, state));
        click("retryDiscovery");
        QVERIFY(waitFor([&] { return !items("stateLabel").isEmpty(); }));
        QVERIFY(items("stateLabel").first()->property("text").toString().contains(state, Qt::CaseInsensitive));
        click("addExisting");
        click(button);
        QVERIFY(waitFor([&] { return message().contains("No unenrolled"); }));
        QVERIFY(items("enrollExisting").isEmpty());
        QFile calls(dir.filePath("calls"));
        QVERIFY(calls.open(QIODevice::ReadOnly));
        const auto log = calls.readAll();
        QCOMPARE(log.count("enroll "), 1);
        QVERIFY(!log.contains("start"));
        QVERIFY(!daemon.requests.join('\n').contains("compartment-start"));
    }

    void theListShowsEachWorkloadWithOnlyItsOfferedButtons()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));

        QQuickWindow window;
        QQmlEngine engine;
        auto *view = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nContainersView {}", {{QStringLiteral("controller"), QVariant::fromValue(&controller)}}));
        QVERIFY(view);
        host(window, view);
        QTest::qWait(100);
        const auto names = allItems(view, QStringLiteral("nameLabel"));
        QCOMPARE(names.size(), 3);
        QCOMPARE(names.at(0)->property("text").toString(), QStringLiteral("Web"));
        QCOMPARE(allItems(view, QStringLiteral("stopButton")).size(), 3); // objects exist per row; visibility carries the rule
        int visibleStart = 0;
        int visibleStop = 0;
        int visibleDisplay = 0;
        for (QQuickItem *item : allItems(view, QStringLiteral("startButton"))) visibleStart += item->isVisible();
        for (QQuickItem *item : allItems(view, QStringLiteral("stopButton"))) visibleStop += item->isVisible();
        for (QQuickItem *item : allItems(view, QStringLiteral("displayButton"))) visibleDisplay += item->isVisible();
        QCOMPARE(visibleStart, 1);
        QCOMPARE(visibleStop, 2);
        QCOMPARE(visibleDisplay, 1);
        QVERIFY(!allItems(view, QStringLiteral("banner")).first()->isVisible());
        delete view;
    }

    void theListSearchesAndGroupsWithoutChangingWhatTheDaemonReported()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.stopPolling();

        QQuickWindow window;
        QQmlEngine engine;
        auto *view = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nContainersView { allowEnrollment: true }", {{QStringLiteral("controller"), QVariant::fromValue(&controller)}}));
        QVERIFY(view);
        host(window, view);
        QTest::qWait(100);
        QVERIFY(waitFor([&] { auto *t = allItems(view, QStringLiteral("listTools")).value(0); return t && t->isVisible(); }));
        QCOMPARE(allItems(view, QStringLiteral("nameLabel")).size(), 3);

        auto *search = allItems(view, QStringLiteral("searchField")).first();
        search->setProperty("text", QStringLiteral("win"));
        QVERIFY(waitFor([&] { return allItems(view, QStringLiteral("nameLabel")).size() == 1; }));
        QCOMPARE(allItems(view, QStringLiteral("nameLabel")).first()->property("text").toString(), QStringLiteral("Windows"));
        search->setProperty("text", QStringLiteral("zzz-nothing"));
        QVERIFY(waitFor([&] { return allItems(view, QStringLiteral("nameLabel")).isEmpty() && allItems(view, QStringLiteral("noMatchLabel")).first()->isVisible(); }));
        search->setProperty("text", QString());
        QVERIFY(waitFor([&] { return allItems(view, QStringLiteral("nameLabel")).size() == 3; }));
        QVERIFY(!allItems(view, QStringLiteral("noMatchLabel")).first()->isVisible());

        // Grouping keeps the same three environments and adds section headers; it never changes what the daemon holds.
        QVERIFY(allItems(view, QStringLiteral("sectionHeader")).isEmpty());
        auto *choice = allItems(view, QStringLiteral("groupChoice")).first();
        choice->setProperty("currentIndex", 3);
        QVERIFY(QMetaObject::invokeMethod(choice, "activated", Q_ARG(int, 3)));
        QVERIFY(waitFor([&] { return !allItems(view, QStringLiteral("sectionHeader")).isEmpty(); }));
        // Headers take room, so the list may show fewer rows at once; nothing is removed.
        QVERIFY(allItems(view, QStringLiteral("nameLabel")).size() >= 2);
        QCOMPARE(controller.model()->count(), 3);
        delete view;
    }

    void anEnvironmentOpensItsOwnPageWithItsStatusAndWhatItCanReach()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setUiMode(QStringLiteral("simple"));
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.stopPolling();

        QQuickWindow window;
        QQmlEngine engine;
        auto *page = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nEnvironmentsPage {}", {{QStringLiteral("manager"), QVariant::fromValue(&controller)}}));
        QVERIFY(page);
        host(window, page);
        QTest::qWait(100);

        // Status is a shape and a word on every row.
        const auto dots = allItems(page, QStringLiteral("stateDot"));
        QCOMPARE(dots.size(), 3);
        for (QQuickItem *dot : dots) QVERIFY(!dot->property("text").toString().isEmpty());

        // Nothing is selected yet: the toolbar's actions are disabled and say why, never hidden.
        QVERIFY(!allItems(page, QStringLiteral("toolbarDetails")).isEmpty());
        QVERIFY(!allItems(page, QStringLiteral("toolbarDetails")).first()->isEnabled());
        QVERIFY(!allItems(page, QStringLiteral("toolbarStart")).first()->isEnabled());

        // Selecting a row enables what that environment offers; the toolbar's Settings opens its page.
        const auto rows = allItems(page, QStringLiteral("tableRow"));
        QCOMPARE(rows.size(), 3);
        QQuickItem *webRow = nullptr;
        for (QQuickItem *row : rows) {
            if (row->property("name").toString() == QStringLiteral("Web")) webRow = row;
        }
        QVERIFY(webRow);
        QVERIFY(QMetaObject::invokeMethod(webRow, "clicked"));
        auto *settings = allItems(page, QStringLiteral("toolbarDetails")).first();
        QVERIFY(waitFor([&] { return settings->isEnabled(); }));
        QVERIFY(allItems(page, QStringLiteral("toolbarStop")).first()->isEnabled());
        QVERIFY(!allItems(page, QStringLiteral("toolbarStart")).first()->isEnabled());
        // A running container offers a terminal; the toolbar says so.
        QVERIFY(allItems(page, QStringLiteral("toolbarTerminal")).first()->isEnabled());
        QVERIFY(QMetaObject::invokeMethod(settings, "clicked"));
        QVERIFY(waitFor([&] { return !allItems(page, QStringLiteral("detailsTitle")).isEmpty(); }));
        QCOMPARE(allItems(page, QStringLiteral("detailsTitle")).first()->property("text").toString(), QStringLiteral("Web"));
        const QString status = allItems(page, QStringLiteral("detailsStatus")).first()->property("text").toString();
        QVERIFY2(status.contains(QStringLiteral("Running")), qPrintable(status));
        QVERIFY(!allItems(page, QStringLiteral("overviewLine")).isEmpty());
        QVERIFY(!allItems(page, QStringLiteral("applicationsTab")).isEmpty());
        // The sections come from the panel registry for Podman in this mode (tracker #1016 section 5): Simple has no Network or
        // Details, and nothing without a working view.
        const auto sectionCounts = [&] {
            QStringList sections;
            for (const char *tab : {"overviewTab", "generalTab", "applicationsTab", "networkTab", "reachTab", "activityTab", "advancedTab"})
                sections << QString::number(allItems(page, QLatin1String(tab)).size());
            return sections.join(QLatin1Char(','));
        };
        QCOMPARE(sectionCounts(), QStringLiteral("1,1,1,0,1,1,0"));
        QVERIFY(allItems(page, QStringLiteral("panel_resources")).isEmpty());
        // Advanced adds them, and lists what has no view yet greyed out with the reason.
        controller.setUiMode(QStringLiteral("advanced"));
        QVERIFY(waitFor([&] { return sectionCounts() == QStringLiteral("1,1,1,1,1,1,1"); }));
        QQuickItem *resources = allItems(page, QStringLiteral("panel_resources")).value(0);
        QVERIFY(resources);
        QVERIFY(!resources->isEnabled());
        QQuickItem *devices = allItems(page, QStringLiteral("panel_devices")).value(0);
        QVERIFY(devices && !devices->isEnabled());
        controller.setUiMode(QStringLiteral("simple"));
        QVERIFY(waitFor([&] { return sectionCounts() == QStringLiteral("1,1,1,0,1,1,0"); }));
        QVERIFY(!allItems(page, QStringLiteral("generalLine")).isEmpty());
        QVERIFY(allItems(page, QStringLiteral("detailsStatus")).first()->property("text").toString().contains(QStringLiteral("Contained")));
        QVERIFY(allItems(page, QStringLiteral("detailTerminal")).first()->isVisible());
        // Only a Distrobox-style container lists what it shares on the Overview.
        QVERIFY(!allItems(page, QStringLiteral("sharingTitle")).first()->isVisible());
        // Only the actions the daemon offered for this state.
        QVERIFY(allItems(page, QStringLiteral("detailStop")).first()->isVisible());
        QVERIFY(!allItems(page, QStringLiteral("detailStart")).first()->isVisible());

        // The reach tab shows the daemon's own panel for this environment, loaded on opening.
        QVERIFY(waitFor([&] { return controller.isolation().value(QStringLiteral("type")).toString() == QStringLiteral("panel"); }));
        QVERIFY(!allItems(page, QStringLiteral("reachTab")).isEmpty());

        QVERIFY(QMetaObject::invokeMethod(allItems(page, QStringLiteral("detailsBack")).first(), "clicked"));
        QVERIFY(waitFor([&] { return allItems(page, QStringLiteral("detailsTitle")).isEmpty(); }));
        delete page;
    }

    void theSurfacesFollowTheSystemColorScheme()
    {
        QQmlEngine engine;
        auto *probe = create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nItem { SystemPalette { id: sys } property color surface: LavenderPalette.surface; property color expected: sys.window; property color text: LavenderPalette.textPrimary; property color expectedText: sys.windowText }", {});
        QVERIFY(probe);
        QCOMPARE(probe->property("surface").value<QColor>(), probe->property("expected").value<QColor>());
        QCOMPARE(probe->property("text").value<QColor>(), probe->property("expectedText").value<QColor>());
        delete probe;
    }

    // Only explicitly enabled on a disposable hosted runner. The daemon inherits this test's private config.
    void nativeBoxWizard()
    {
        if (qgetenv("RAINBOW_NATIVE_UI") != "1" || qgetenv("RUNNER_ENVIRONMENT") != "github-hosted")
            QSKIP("Needs a disposable rootless Podman runner");
        const QString socket = QString::fromUtf8(qgetenv("XDG_RUNTIME_DIR")) + "/rainbow-virtd/agent.sock";
        QProcess daemon;
        daemon.setProcessChannelMode(QProcess::ForwardedChannels);
        daemon.start("rainbow-virtd", {"--listen", socket});
        QVERIFY(daemon.waitForStarted());
        QTRY_VERIFY_WITH_TIMEOUT(QFile::exists(socket), 10000);
        ContainersController controller;
        controller.setSocketPath(socket);
        controller.refresh();
        QTRY_VERIFY_WITH_TIMEOUT(controller.connected(), 10000);
        QCOMPARE(controller.model()->count(), 0);
        QQuickWindow window;
        QQmlEngine engine;
        auto *frame = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nManagerWindow { startCreate: true }",
                                                         {{"manager", QVariant::fromValue(&controller)}}));
        QVERIFY(frame);
        host(window, frame);
        window.resize(1280, 800);
        frame->setSize(QSizeF(1280, 800));
        auto item = [&](const QString &key) { return allItems(frame, key).value(0); };
        auto box = [&]() -> QQuickItem * {
            for (auto *row : allItems(frame, "directProviderRow"))
                if (row->property("providerId").toString() == "distrobox") return row;
            return nullptr;
        };
        QTRY_VERIFY_WITH_TIMEOUT(item("directSetupSwitch"), 30000);
        QVERIFY(QMetaObject::invokeMethod(item("directSetupSwitch"), "clicked"));
        QTRY_VERIFY_WITH_TIMEOUT(box(), 30000);
        QVERIFY(QMetaObject::invokeMethod(box(), "clicked"));
        const QString name = "rainbow-" + QUuid::createUuid().toString(QUuid::WithoutBraces);
        item("planName")->setProperty("text", name);
        item("planImage")->setProperty("text", "quay.io/toolbx/ubuntu-toolbox:24.04");
        QVERIFY(item("acceptDistroboxImage")->isVisible());
        item("acceptDistroboxImage")->setProperty("checked", true);
        QTRY_VERIFY_WITH_TIMEOUT(item("planCreate")->isEnabled(), 40000);
        QVERIFY(QMetaObject::invokeMethod(item("planCreate"), "clicked"));
        QTRY_VERIFY_WITH_TIMEOUT(!controller.creating(), 300000);
        QVERIFY2(!controller.lastResultIsError(), qPrintable(controller.lastResult()));
        QTRY_COMPARE_WITH_TIMEOUT(controller.model()->count(), 1, 15000);
        const auto row = controller.model()->get(name);
        QCOMPARE(row.value("kind").toString(), QStringLiteral("INTEGRATED_CONTAINER"));
        const auto instance = row.value("instanceId").toString();
        QSignalSpy checked(&controller, &ContainersController::boxResult);
        controller.boxAction(name, instance, "check", {});
        QTRY_VERIFY_WITH_TIMEOUT(!checked.isEmpty(), 15000);
        QVERIFY2(checked.last().at(3).toString().isEmpty(), qPrintable(checked.last().at(3).toString()));
        controller.deleteContainer(name, "wrong-name");
        QVERIFY(controller.lastResultIsError());
        QCOMPARE(controller.model()->count(), 1);
        controller.deleteContainer(name, name);
        QTRY_COMPARE_WITH_TIMEOUT(controller.model()->count(), 0, 30000);
        QVERIFY2(!controller.lastResultIsError(), qPrintable(controller.lastResult()));
        delete frame;
        daemon.terminate();
        daemon.waitForFinished();
    }

    void nativeBoxActionsFollowTheSelectedRuntime()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.stopPolling();
        QQuickWindow window;
        QQmlEngine engine;
        auto *page = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nEnvironmentDetailsPage { workloadId: \"dev\"; section: \"apps\" }",
                                                        {{"manager", QVariant::fromValue(&controller)}}));
        QVERIFY(page);
        host(window, page);
        QVERIFY(waitFor([&] { return page->property("nativeBox").toBool(); }));
        QVERIFY(allItems(page, "detailTerminal").first()->isVisible());
        QVERIFY(allItems(page, "boxUpgrade").first()->isVisible());
        QVERIFY(allItems(page, "boxDesktopFile").first()->isVisible());
        QCOMPARE(daemon.requests.join('\n').count("compartment-distrobox dev "), 1);
        page->setProperty("workloadId", "web");
        QVERIFY(!page->property("nativeBox").toBool());
        QVERIFY(!allItems(page, "boxUpgrade").first()->isVisible());
        delete page;
    }

    void clickingStartAsksTheDaemonAndTheRowFollows()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        QQuickWindow window;
        QQmlEngine engine;
        auto *view = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nContainersView {}", {{QStringLiteral("controller"), QVariant::fromValue(&controller)}}));
        QVERIFY(view);
        host(window, view);
        QTest::qWait(100);
        QQuickItem *start = nullptr;
        for (QQuickItem *item : allItems(view, QStringLiteral("startButton"))) {
            if (item->isVisible()) start = item;
        }
        QVERIFY(start);
        QVERIFY(QMetaObject::invokeMethod(start, "clicked"));
        QVERIFY(waitFor([&] { return controller.runningCount() == 3; }));
        QVERIFY(daemon.requests.join(QLatin1Char('\n')).contains(QStringLiteral("compartment-start dev")));
        delete view;
    }

    void anUnreachableDaemonShowsABannerOverTheLastState()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        daemon.answering = false;
        controller.refresh();
        QVERIFY(waitFor([&] { return !controller.connected(); }));
        QQuickWindow window;
        QQmlEngine engine;
        auto *view = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nContainersView {}", {{QStringLiteral("controller"), QVariant::fromValue(&controller)}}));
        QVERIFY(view);
        host(window, view);
        QTest::qWait(100);
        QQuickItem *banner = allItems(view, QStringLiteral("banner")).first();
        QVERIFY(banner->isVisible());
        QVERIFY(banner->property("text").toString().startsWith(QStringLiteral("Showing the last known state")));
        QCOMPARE(allItems(view, QStringLiteral("nameLabel")).size(), 3);
        delete view;
    }

    // Click the first visible button with this name and wait for the daemon-confirmed state of the first row.
    static bool clickAndExpect(QQuickWindow &window, QQuickItem *view, ContainersController &controller, const QString &button, const QString &expectedState)
    {
        QQuickItem *target = nullptr;
        for (QQuickItem *item : allItems(view, button)) {
            if (item->isVisible()) {
                target = item;
                break;
            }
        }
        if (!target || !QMetaObject::invokeMethod(target, "clicked")) {
            return false;
        }
        return waitFor([&] { return controller.model()->data(controller.model()->index(0, 0), WorkloadModel::StateLabelRole).toString() == expectedState; });
    }

    void everyActionButtonChangesTheRowAndReportsTheOutcome()
    {
        FakeDaemon daemon;
        daemon.setState(QStringLiteral("win"), QStringLiteral("exited"));
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        QQuickWindow window;
        QQmlEngine engine;
        auto *view = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nContainersView {}", {{QStringLiteral("controller"), QVariant::fromValue(&controller)}}));
        QVERIFY(view);
        host(window, view);
        QTest::qWait(100);
        QVERIFY(clickAndExpect(window, view, controller, QStringLiteral("pauseButton"), QStringLiteral("Paused")));
        QTest::qWait(100);
        QVERIFY(clickAndExpect(window, view, controller, QStringLiteral("resumeButton"), QStringLiteral("Running")));
        QTest::qWait(100);
        QVERIFY(clickAndExpect(window, view, controller, QStringLiteral("stopButton"), QStringLiteral("Exited")));
        QTest::qWait(100);
        QVERIFY(clickAndExpect(window, view, controller, QStringLiteral("startButton"), QStringLiteral("Running")));
        QTest::qWait(100);
        const QString result = allItems(view, QStringLiteral("resultLabel")).first()->property("text").toString();
        QCOMPARE(result, QStringLiteral("Started Web"));
        delete view;
    }

    void theCreationPanelShowsThreeOutcomesTheUuidAndTheRetry()
    {
        QTemporaryDir state;
        qputenv("XDG_STATE_HOME", state.path().toUtf8());
        QDir().mkpath(state.path() + QStringLiteral("/lavender-containers"));
        QFile file(state.path() + QStringLiteral("/lavender-containers/pending-creation.json"));
        QVERIFY(file.open(QIODevice::WriteOnly));
        file.write("{\"kind\":\"vm\",\"name\":\"vm1\",\"id\":\"vm1\",\"uuid\":\"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee\",\"define\":\"ok\",\"enroll\":\"failed\",\"inventory\":\"pending\",\"retryable\":true}");
        file.close();
        ContainersController controller;
        QQuickWindow window;
        QQmlEngine engine;
        auto *view = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nCreationStatus {}", {{QStringLiteral("controller"), QVariant::fromValue(&controller)}}));
        QVERIFY(view);
        host(window, view);
        QTest::qWait(100);
        QCOMPARE(allItems(view, QStringLiteral("defineLabel")).first()->property("text").toString(), QStringLiteral("Defined: done"));
        QCOMPARE(allItems(view, QStringLiteral("enrollLabel")).first()->property("text").toString(), QStringLiteral("Enrolled: failed"));
        QCOMPARE(allItems(view, QStringLiteral("inventoryLabel")).first()->property("text").toString(), QStringLiteral("In the daemon's list: not yet"));
        QCOMPARE(allItems(view, QStringLiteral("uuidLabel")).first()->property("text").toString(), QStringLiteral("VM ID: aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"));
        QVERIFY(allItems(view, QStringLiteral("retryButton")).first()->isVisible());
        delete view;
    }

    static bool openForm(FormRig &rig)
    {
        rig.controller.setSocketPath(rig.daemon.socketPath());
        rig.controller.loadCapabilities();
        if (!waitFor([&] { return rig.controller.capabilities().value(QStringLiteral("loaded")).toBool(); })) {
            return false;
        }
        rig.form = qobject_cast<QQuickItem *>(create(rig.engine, "import QtQuick\nimport Lavender.Containers 1.0\nCreateVmForm {}", {{QStringLiteral("controller"), QVariant::fromValue(&rig.controller)}}));
        if (!rig.form) {
            return false;
        }
        host(rig.window, rig.form);
        QTest::qWait(100);
        return true;
    }

    static QQuickItem *field(FormRig &rig, const QString &name)
    {
        const auto items = allItems(rig.form, name);
        return items.isEmpty() ? nullptr : items.first();
    }

    static QString problems(FormRig &rig)
    {
        QStringList list;
        for (QQuickItem *item : allItems(rig.form, QStringLiteral("problemItem"))) {
            list << item->property("text").toString();
        }
        return list.join(QLatin1Char('\n'));
    }

    static QJsonObject fixtures(const QString &group)
    {
        QFile file(QStringLiteral(SPEC_FIXTURES));
        if (!file.open(QIODevice::ReadOnly)) {
            return {};
        }
        return QJsonDocument::fromJson(file.readAll()).object().value(group).toObject();
    }

    // The form is driven exactly as a person would, and what it sends is compared with a spec the daemon's own tests decode with
    // the real Kotlin classes (SpecFixturesTest). A name the daemon would not accept fails here, not on a user's machine.
    void everyVmChoiceSendsASpecTheRealDaemonDecodes()
    {
        qputenv("XDG_DATA_HOME", "/data");
        qputenv("XDG_RUNTIME_DIR", "/run/user/1000");
        const QJsonObject expected = fixtures(QStringLiteral("vm"));
        QVERIFY2(!expected.isEmpty(), "spec-fixtures.json is missing");
        const QString name = QStringLiteral("vmNameField");
        const QList<QPair<QString, QList<Step>>> scenarios = {
            {QStringLiteral("linux-x86_64-kvm-uefi-spice-user"), {{name, QStringLiteral("text"), QStringLiteral("t")}}},
            {QStringLiteral("linux-aarch64-emulated"), {{name, QStringLiteral("text"), QStringLiteral("t")}, {QStringLiteral("archBox"), QStringLiteral("currentIndex"), 1}, {QStringLiteral("accelBox"), QStringLiteral("currentIndex"), 1}}},
            {QStringLiteral("linux-riscv64-emulated"), {{name, QStringLiteral("text"), QStringLiteral("t")}, {QStringLiteral("archBox"), QStringLiteral("currentIndex"), 2}, {QStringLiteral("accelBox"), QStringLiteral("currentIndex"), 1}}},
            {QStringLiteral("linux-ppc64le-emulated"), {{name, QStringLiteral("text"), QStringLiteral("t")}, {QStringLiteral("archBox"), QStringLiteral("currentIndex"), 3}, {QStringLiteral("accelBox"), QStringLiteral("currentIndex"), 1}}},
            {QStringLiteral("linux-s390x-emulated-no-display"), {{name, QStringLiteral("text"), QStringLiteral("t")}, {QStringLiteral("archBox"), QStringLiteral("currentIndex"), 4}, {QStringLiteral("accelBox"), QStringLiteral("currentIndex"), 1}}},
            {QStringLiteral("linux-x86_64-bios"), {{name, QStringLiteral("text"), QStringLiteral("t")}, {QStringLiteral("firmwareBox"), QStringLiteral("currentIndex"), 0}}},
            {QStringLiteral("linux-x86_64-secure-boot"), {{name, QStringLiteral("text"), QStringLiteral("t")}, {QStringLiteral("firmwareBox"), QStringLiteral("currentIndex"), 2}}},
            {QStringLiteral("linux-vnc"), {{name, QStringLiteral("text"), QStringLiteral("t")}, {QStringLiteral("displayBox"), QStringLiteral("currentIndex"), 1}}},
            {QStringLiteral("linux-no-display"), {{name, QStringLiteral("text"), QStringLiteral("t")}, {QStringLiteral("displayBox"), QStringLiteral("currentIndex"), 2}}},
            {QStringLiteral("linux-no-network"), {{name, QStringLiteral("text"), QStringLiteral("t")}, {QStringLiteral("networkBox"), QStringLiteral("currentIndex"), 1}}},
            {QStringLiteral("linux-bridge"), {{name, QStringLiteral("text"), QStringLiteral("t")}, {QStringLiteral("networkBox"), QStringLiteral("currentIndex"), 2}, {QStringLiteral("bridgeField"), QStringLiteral("text"), QStringLiteral("virbr0")}}},
            {QStringLiteral("linux-aarch64-installer-on-usb"), {{name, QStringLiteral("text"), QStringLiteral("t")}, {QStringLiteral("archBox"), QStringLiteral("currentIndex"), 1}, {QStringLiteral("accelBox"), QStringLiteral("currentIndex"), 1}, {QStringLiteral("vmMediaField"), QStringLiteral("text"), QStringLiteral("/iso/arm.iso")}}},
            {QStringLiteral("linux-x86_64-everything-advanced"), {{name, QStringLiteral("text"), QStringLiteral("t")}, {QStringLiteral("vmDiskField"), QStringLiteral("text"), QStringLiteral("8")},
                {QStringLiteral("advancedCheck"), QStringLiteral("checked"), true}, {QStringLiteral("machineBox"), QStringLiteral("currentIndex"), 1}, {QStringLiteral("vmFoldersArea"), QStringLiteral("text"), QStringLiteral("/srv/data")},
                {QStringLiteral("vmWritableCheck"), QStringLiteral("checked"), true}, {QStringLiteral("vmAudioCheck"), QStringLiteral("checked"), true}, {QStringLiteral("pinningField"), QStringLiteral("text"), QStringLiteral("0,1")},
                {QStringLiteral("hugepagesCheck"), QStringLiteral("checked"), true}, {QStringLiteral("iothreadsCheck"), QStringLiteral("checked"), true}, {QStringLiteral("vmMediaField"), QStringLiteral("text"), QStringLiteral("/iso/x.iso")}}},
            {"android-x86_64", {{name, "text", "t"}, {"guestBox", "currentIndex", 2}}},
            {"other-x86_64", {{name, "text", "t"}, {"guestBox", "currentIndex", 3}}},
            {QStringLiteral("windows-11"), {{name, QStringLiteral("text"), QStringLiteral("w")}, {QStringLiteral("guestBox"), QStringLiteral("currentIndex"), 1}, {QStringLiteral("vmMediaField"), QStringLiteral("text"), QStringLiteral("/iso/win.iso")},
                {QStringLiteral("vmDriversField"), QStringLiteral("text"), QStringLiteral("/iso/virtio-win.iso")}}},
        };
        QCOMPARE(scenarios.size(), expected.size()); // every fixture is driven, and every driven scenario has a fixture
        for (const auto &scenario : scenarios) {
            QVERIFY2(expected.contains(scenario.first), qPrintable(scenario.first));
            FormRig rig;
            QVERIFY(openForm(rig));
            for (const Step &step : scenario.second) {
                QQuickItem *item = field(rig, step.field);
                QVERIFY2(item, qPrintable(step.field));
                item->setProperty(step.property.toUtf8().constData(), step.value);
                QTest::qWait(20);
            }
            QTest::qWait(30);
            const QJsonObject built = QJsonObject::fromVariantMap(toMap(rig.form->property("spec")));
            QVERIFY2(built == expected.value(scenario.first).toObject(),
                     qPrintable(scenario.first + QStringLiteral("\nbuilt:    ") + QString::fromUtf8(QJsonDocument(built).toJson(QJsonDocument::Compact))
                                + QStringLiteral("\nexpected: ") + QString::fromUtf8(QJsonDocument(expected.value(scenario.first).toObject()).toJson(QJsonDocument::Compact))));
            delete rig.form;
        }
    }

    void everyContainerChoiceSendsASpecTheRealDaemonDecodes()
    {
        const QJsonObject expected = fixtures(QStringLiteral("container"));
        QVERIFY2(!expected.isEmpty(), "spec-fixtures.json is missing");
        const QList<QPair<QString, QList<Step>>> scenarios = {
            {QStringLiteral("default"), {}},
            {QStringLiteral("pull-home-ro-dri-host-network"), {{QStringLiteral("pullCheck"), QStringLiteral("checked"), true}, {QStringLiteral("homeBox"), QStringLiteral("currentIndex"), 1}, {QStringLiteral("gpuBox"), QStringLiteral("currentIndex"), 1},
                {QStringLiteral("networkBox"), QStringLiteral("currentIndex"), 1}, {QStringLiteral("displayCheck"), QStringLiteral("checked"), true}, {QStringLiteral("audioCheck"), QStringLiteral("checked"), true}}},
            {QStringLiteral("home-rw-nvidia-no-network"), {{QStringLiteral("homeBox"), QStringLiteral("currentIndex"), 2}, {QStringLiteral("gpuBox"), QStringLiteral("currentIndex"), 2}, {QStringLiteral("networkBox"), QStringLiteral("currentIndex"), 2}}},
            {QStringLiteral("dri-and-nvidia-limits-folders"), {{QStringLiteral("gpuBox"), QStringLiteral("currentIndex"), 3}, {QStringLiteral("memoryField"), QStringLiteral("text"), QStringLiteral("2048")},
                {QStringLiteral("cpusField"), QStringLiteral("text"), QStringLiteral("1.5")}, {QStringLiteral("foldersArea"), QStringLiteral("text"), QStringLiteral("/srv/data\n/home/u/src")}}},
        };
        QCOMPARE(scenarios.size(), expected.size());
        for (const auto &scenario : scenarios) {
            QVERIFY2(expected.contains(scenario.first), qPrintable(scenario.first));
            QQuickWindow window;
            QQmlEngine engine;
            auto *form = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nCreateContainerForm {}"));
            QVERIFY(form);
            host(window, form);
            auto find = [&](const QString &name) { const auto items = allItems(form, name); return items.isEmpty() ? nullptr : items.first(); };
            QVERIFY(find(QStringLiteral("nameField")));
            find(QStringLiteral("nameField"))->setProperty("text", QStringLiteral("c"));
            find(QStringLiteral("imageField"))->setProperty("text", QStringLiteral("fedora:latest"));
            for (const Step &step : scenario.second) {
                QQuickItem *item = find(step.field);
                QVERIFY2(item, qPrintable(step.field));
                item->setProperty(step.property.toUtf8().constData(), step.value);
                QTest::qWait(20);
            }
            QTest::qWait(30);
            const QJsonObject built = QJsonObject::fromVariantMap(toMap(form->property("spec")));
            QVERIFY2(built == expected.value(scenario.first).toObject(),
                     qPrintable(scenario.first + QStringLiteral("\nbuilt:    ") + QString::fromUtf8(QJsonDocument(built).toJson(QJsonDocument::Compact))
                                + QStringLiteral("\nexpected: ") + QString::fromUtf8(QJsonDocument(expected.value(scenario.first).toObject()).toJson(QJsonDocument::Compact))));
            delete form;
        }
    }

    void rulesTheDaemonEnforcesPerArchitectureAreShownBeforeSubmit()
    {
        FormRig rig;
        QVERIFY(openForm(rig));
        field(rig, QStringLiteral("vmNameField"))->setProperty("text", QStringLiteral("t"));
        field(rig, QStringLiteral("vmDiskField"))->setProperty("text", QStringLiteral("2"));
        field(rig, QStringLiteral("archBox"))->setProperty("currentIndex", 1);
        field(rig, QStringLiteral("accelBox"))->setProperty("currentIndex", 1);
        field(rig, QStringLiteral("firmwareBox"))->setProperty("currentIndex", 0);
        QTest::qWait(50);
        QVERIFY2(problems(rig).contains(QStringLiteral("ARM 64 guests boot through UEFI")), qPrintable(problems(rig)));
        field(rig, QStringLiteral("firmwareBox"))->setProperty("currentIndex", 2);
        QTest::qWait(50);
        QVERIFY(problems(rig).contains(QStringLiteral("Secure Boot is offered on x86-64 only")));
        field(rig, QStringLiteral("archBox"))->setProperty("currentIndex", 4);
        field(rig, QStringLiteral("firmwareBox"))->setProperty("currentIndex", 1);
        field(rig, QStringLiteral("vmAudioCheck"))->setProperty("checked", true);
        field(rig, QStringLiteral("vmMediaField"))->setProperty("text", QStringLiteral("/iso/z.iso"));
        QTest::qWait(50);
        QVERIFY(problems(rig).contains(QStringLiteral("IBM Z guests have no sound device")));
        QVERIFY(problems(rig).contains(QStringLiteral("no USB or SATA bus for an installer image")));
        QVERIFY(field(rig, QStringLiteral("s390xNote"))->isVisible());
        delete rig.form;
    }

    void everyLabelAndCheckBoxLabelIsReadableOnItsPanel()
    {
        // The checker itself must catch the failure that shipped: a stock CheckBox on our dark panel.
        {
            QQuickWindow window;
            QQmlEngine engine;
            auto *bad = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport QtQuick.Controls\nRectangle { color: \"#1F1C36\"; width: 200; height: 50; CheckBox { text: \"Advanced\" } }"));
            QVERIFY(bad);
            host(window, bad);
            int scanned = 0;
            QVERIFY(!lowContrast(bad, &scanned).isEmpty());
            QVERIFY(scanned > 0);
            delete bad;
        }
        // Every form and view, in the states that add labels: problems, hints, rows with a question open.
        {
            FormRig rig;
            QVERIFY(openForm(rig));
            field(rig, QStringLiteral("guestBox"))->setProperty("currentIndex", 1);
            field(rig, QStringLiteral("advancedCheck"))->setProperty("checked", true);
            field(rig, QStringLiteral("archBox"))->setProperty("currentIndex", 4);
            QTest::qWait(80);
            int scanned = 0;
            const QStringList failures = lowContrast(rig.form, &scanned);
            QVERIFY2(failures.isEmpty(), qPrintable(failures.join(QLatin1Char('\n'))));
            QVERIFY2(scanned >= 10, qPrintable(QString::number(scanned)));
            delete rig.form;
        }
        {
            QQuickWindow window;
            QQmlEngine engine;
            auto *form = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nCreateContainerForm {}"));
            QVERIFY(form);
            host(window, form);
            QTest::qWait(50);
            int scanned = 0;
            const QStringList failures = lowContrast(form, &scanned);
            QVERIFY2(failures.isEmpty(), qPrintable(failures.join(QLatin1Char('\n'))));
            QVERIFY2(scanned >= 6, qPrintable(QString::number(scanned)));
            delete form;
        }
        {
            RowView rig;
            QVERIFY(openRows(rig));
            openMore(rig, 2);
            QVERIFY(QMetaObject::invokeMethod(visibleIn(rig.view, QStringLiteral("deleteVmButton")).first(), "clicked"));
            QTest::qWait(50);
            visibleIn(rig.view, QStringLiteral("deleteDisksCheck")).first()->setProperty("checked", true);
            QTest::qWait(50);
            int scanned = 0;
            const QStringList failures = lowContrast(rig.view, &scanned);
            QVERIFY2(failures.isEmpty(), qPrintable(failures.join(QLatin1Char('\n'))));
            QVERIFY2(scanned >= 12, qPrintable(QString::number(scanned)));
            delete rig.view;
        }
    }

    void whatLibvirtReportsDecidesWhichChoicesAreOffered()
    {
        // No SPICE for ARM 64 here: the choice is disabled with the plain words, and picking it is refused before submit.
        {
            FormRig rig;
            rig.daemon.arm64HasSpice = false;
            QVERIFY(openForm(rig));
            field(rig, QStringLiteral("vmNameField"))->setProperty("text", QStringLiteral("a"));
            field(rig, QStringLiteral("vmDiskField"))->setProperty("text", QStringLiteral("2"));
            field(rig, QStringLiteral("archBox"))->setProperty("currentIndex", 1);
            field(rig, QStringLiteral("accelBox"))->setProperty("currentIndex", 1);
            QTest::qWait(50);
            const QVariantList choices = rig.form->property("displayChoices").value<QJSValue>().toVariant().toList();
            QVERIFY(!choices.at(0).toMap().value(QStringLiteral("enabled")).toBool());
            QVERIFY(choices.at(0).toMap().value(QStringLiteral("text")).toString().contains(QStringLiteral("not available on this computer")));
            QVERIFY(choices.at(1).toMap().value(QStringLiteral("enabled")).toBool());
            QVERIFY2(problems(rig).contains(QStringLiteral("SPICE is not available on this computer for aarch64")), qPrintable(problems(rig)));
            field(rig, QStringLiteral("displayBox"))->setProperty("currentIndex", 1);
            QTest::qWait(50);
            QVERIFY2(rig.form->property("valid").toBool(), qPrintable(problems(rig)));
            // Video: QXL and VGA exist on x86 only here, and libvirt lists only virtio for ARM.
            field(rig, QStringLiteral("videoBox"))->setProperty("currentIndex", 1);
            QTest::qWait(50);
            QVERIFY(problems(rig).contains(QStringLiteral("QXL video is not available on this computer for aarch64")));
            delete rig.form;
        }
        // No TPM models: a Windows guest is refused in plain words.
        {
            FormRig rig;
            rig.daemon.x86HasTpm = false;
            QVERIFY(openForm(rig));
            field(rig, QStringLiteral("guestBox"))->setProperty("currentIndex", 1);
            QTest::qWait(50);
            QVERIFY2(problems(rig).contains(QStringLiteral("A TPM is not available on this computer for x86_64")), qPrintable(problems(rig)));
            delete rig.form;
        }
        // No UEFI loader: UEFI and Secure Boot are disabled and refused, BIOS stays.
        {
            FormRig rig;
            rig.daemon.x86HasUefi = false;
            QVERIFY(openForm(rig));
            QTest::qWait(50);
            const QVariantList choices = rig.form->property("firmwareChoices").value<QJSValue>().toVariant().toList();
            QVERIFY(choices.at(0).toMap().value(QStringLiteral("enabled")).toBool());
            QVERIFY(!choices.at(1).toMap().value(QStringLiteral("enabled")).toBool());
            QVERIFY(!choices.at(2).toMap().value(QStringLiteral("enabled")).toBool());
            QVERIFY2(problems(rig).contains(QStringLiteral("UEFI firmware is not available on this computer for x86_64")), qPrintable(problems(rig)));
            delete rig.form;
        }
        // Windows must not get virtio video, whatever libvirt lists.
        {
            FormRig rig;
            QVERIFY(openForm(rig));
            field(rig, QStringLiteral("guestBox"))->setProperty("currentIndex", 1);
            field(rig, QStringLiteral("videoBox"))->setProperty("currentIndex", 0);
            QTest::qWait(50);
            QVERIFY(problems(rig).contains(QStringLiteral("Windows has no built-in driver for virtio video")));
            delete rig.form;
        }
        // When libvirt gave no answer for the architecture, nothing is invented: the host probes decide, as before.
        {
            FormRig rig;
            rig.daemon.domainCapabilitiesKnown = false;
            QVERIFY(openForm(rig));
            field(rig, QStringLiteral("vmNameField"))->setProperty("text", QStringLiteral("k"));
            field(rig, QStringLiteral("vmDiskField"))->setProperty("text", QStringLiteral("2"));
            QTest::qWait(50);
            QVERIFY2(rig.form->property("valid").toBool(), qPrintable(problems(rig)));
            delete rig.form;
        }
    }

    void aLinuxVmFormIsValidOnlyWhenTheHostCanRunIt()
    {
        QTemporaryDir data;
        qputenv("XDG_DATA_HOME", data.path().toUtf8());
        FormRig rig;
        QVERIFY(openForm(rig));
        QVERIFY(!rig.form->property("valid").toBool()); // no name yet
        field(rig, QStringLiteral("vmNameField"))->setProperty("text", QStringLiteral("lin"));
        field(rig, QStringLiteral("vmDiskField"))->setProperty("text", QStringLiteral("2"));
        QTest::qWait(50);
        QVERIFY2(rig.form->property("valid").toBool(), qPrintable(problems(rig)));
        const QVariantMap spec = toMap(rig.form->property("spec"));
        QCOMPARE(spec.value(QStringLiteral("guest")).toString(), QStringLiteral("LINUX"));
        QCOMPARE(spec.value(QStringLiteral("acceleration")).toString(), QStringLiteral("KVM"));
        QCOMPARE(spec.value(QStringLiteral("video")).toString(), QStringLiteral("VIRTIO"));
        QVERIFY(spec.value(QStringLiteral("disks")).toList().at(0).toMap().value(QStringLiteral("path")).toString().startsWith(data.path()));
        QSignalSpy submitted(rig.form, SIGNAL(submitted(QVariant)));
        QVERIFY(QMetaObject::invokeMethod(field(rig, QStringLiteral("vmCreateButton")), "clicked"));
        QCOMPARE(submitted.count(), 1);
        delete rig.form;
    }

    void choicesTheProbeRulesOutAreRefusedBeforeSubmit()
    {
        FormRig rig;
        rig.daemon.kvmAvailable = false;
        QVERIFY(openForm(rig));
        field(rig, QStringLiteral("vmNameField"))->setProperty("text", QStringLiteral("lin"));
        field(rig, QStringLiteral("vmDiskField"))->setProperty("text", QStringLiteral("2"));
        QTest::qWait(50);
        QVERIFY(!rig.form->property("valid").toBool());
        QVERIFY2(problems(rig).contains(QStringLiteral("KVM is not available: /dev/kvm does not exist")), qPrintable(problems(rig)));
        QVERIFY(!field(rig, QStringLiteral("vmCreateButton"))->property("enabled").toBool());
        // The evidence is shown in the probe's own words.
        QVERIFY(field(rig, QStringLiteral("evidenceLabel"))->property("text").toString().contains(QStringLiteral("/dev/kvm does not exist")));
        // Emulation is what the probe offers, so choosing it clears the problem.
        field(rig, QStringLiteral("accelBox"))->setProperty("currentIndex", 1);
        QTest::qWait(50);
        QVERIFY2(rig.form->property("valid").toBool(), qPrintable(problems(rig)));
        // An architecture that is only emulated cannot be run with KVM.
        field(rig, QStringLiteral("accelBox"))->setProperty("currentIndex", 0);
        QTest::qWait(50);
        QVERIFY(!rig.form->property("valid").toBool());
        delete rig.form;
    }

    void anArchitectureThatIsOnlyEmulatedNeedsEmulationNotKvm()
    {
        FormRig rig;
        QVERIFY(openForm(rig));
        field(rig, QStringLiteral("vmNameField"))->setProperty("text", QStringLiteral("arm"));
        field(rig, QStringLiteral("vmDiskField"))->setProperty("text", QStringLiteral("2"));
        field(rig, QStringLiteral("archBox"))->setProperty("currentIndex", 1);
        QTest::qWait(50);
        QVERIFY2(problems(rig).contains(QStringLiteral("aarch64 is not native on this host")), qPrintable(problems(rig)));
        field(rig, QStringLiteral("accelBox"))->setProperty("currentIndex", 1);
        QTest::qWait(50);
        QVERIFY2(rig.form->property("valid").toBool(), qPrintable(problems(rig)));
        field(rig, QStringLiteral("archBox"))->setProperty("currentIndex", 2); // riscv64 is not installed here
        QTest::qWait(50);
        QVERIFY(problems(rig).contains(QStringLiteral("no emulator installed for riscv64")));
        delete rig.form;
    }

    void windowsGetsItsMinimumsItsDriverDiskAndVideoItCanBoot()
    {
        QTemporaryDir data;
        qputenv("XDG_DATA_HOME", data.path().toUtf8());
        FormRig rig;
        QVERIFY(openForm(rig));
        field(rig, QStringLiteral("vmNameField"))->setProperty("text", QStringLiteral("win11"));
        field(rig, QStringLiteral("vmDiskField"))->setProperty("text", QStringLiteral("2"));
        field(rig, QStringLiteral("vmMemoryField"))->setProperty("text", QStringLiteral("1024"));
        field(rig, QStringLiteral("guestBox"))->setProperty("currentIndex", 1);
        QTest::qWait(50);
        // Choosing Windows raises the defaults to the minimums.
        QCOMPARE(field(rig, QStringLiteral("vmDiskField"))->property("text").toString(), QStringLiteral("64"));
        QCOMPARE(field(rig, QStringLiteral("vmMemoryField"))->property("text").toString(), QStringLiteral("4096"));
        QCOMPARE(field(rig, QStringLiteral("vmCpusField"))->property("text").toString(), QStringLiteral("2"));
        QVERIFY(field(rig, QStringLiteral("windowsNote"))->isVisible());
        // Lowering them again is refused in plain words.
        field(rig, QStringLiteral("vmMemoryField"))->setProperty("text", QStringLiteral("2048"));
        field(rig, QStringLiteral("vmCpusField"))->setProperty("text", QStringLiteral("1"));
        field(rig, QStringLiteral("vmDiskField"))->setProperty("text", QStringLiteral("32"));
        QTest::qWait(50);
        const QString text = problems(rig);
        QVERIFY2(text.contains(QStringLiteral("at least 4096 MiB")) && text.contains(QStringLiteral("at least 2 virtual CPUs")) && text.contains(QStringLiteral("at least 64 GiB")), qPrintable(text));
        field(rig, QStringLiteral("vmMemoryField"))->setProperty("text", QStringLiteral("4096"));
        field(rig, QStringLiteral("vmCpusField"))->setProperty("text", QStringLiteral("2"));
        field(rig, QStringLiteral("vmDiskField"))->setProperty("text", QStringLiteral("64"));
        field(rig, QStringLiteral("firmwareBox"))->setProperty("currentIndex", 0);
        QTest::qWait(50);
        QVERIFY(problems(rig).contains(QStringLiteral("needs UEFI firmware")));
        // Secure Boot is offered, and refused here because the fake host has no signed firmware.
        field(rig, QStringLiteral("firmwareBox"))->setProperty("currentIndex", 2);
        QTest::qWait(50);
        QVERIFY2(problems(rig).contains(QStringLiteral("Secure Boot is not available: no secure boot firmware descriptor")), qPrintable(problems(rig)));
        field(rig, QStringLiteral("firmwareBox"))->setProperty("currentIndex", 1);
        QTest::qWait(50);
        const QVariantMap spec = toMap(rig.form->property("spec"));
        QCOMPARE(spec.value(QStringLiteral("guest")).toString(), QStringLiteral("WINDOWS_11"));
        QVERIFY(spec.value(QStringLiteral("tpm")).toBool());
        QCOMPARE(spec.value(QStringLiteral("video")).toString(), QStringLiteral("QXL"));
        QCOMPARE(spec.value(QStringLiteral("firmware")).toString(), QStringLiteral("UEFI"));
        const QVariantList disks = spec.value(QStringLiteral("disks")).toList();
        QCOMPARE(disks.size(), 1);
        QCOMPARE(disks.at(0).toMap().value(QStringLiteral("createSizeGiB")).toInt(), 64);
        QCOMPARE(disks.at(0).toMap().value(QStringLiteral("bus")).toString(), QStringLiteral("SATA"));
        // Installer and driver images become read-only CD-ROMs, in that order, once they exist.
        const QString iso = data.path() + QStringLiteral("/install.iso");
        const QString drivers = data.path() + QStringLiteral("/virtio-win.iso");
        field(rig, QStringLiteral("vmMediaField"))->setProperty("text", iso);
        field(rig, QStringLiteral("vmDriversField"))->setProperty("text", drivers);
        QTest::qWait(50);
        QVERIFY(problems(rig).contains(QStringLiteral("installer image does not exist")));
        QVERIFY(problems(rig).contains(QStringLiteral("driver image does not exist")));
        for (const QString &path : {iso, drivers}) {
            QFile file(path);
            QVERIFY(file.open(QIODevice::WriteOnly));
        }
        field(rig, QStringLiteral("vmMediaField"))->setProperty("text", iso + QLatin1Char(' '));
        field(rig, QStringLiteral("vmMediaField"))->setProperty("text", iso);
        field(rig, QStringLiteral("vmDriversField"))->setProperty("text", drivers + QLatin1Char(' '));
        field(rig, QStringLiteral("vmDriversField"))->setProperty("text", drivers);
        QTest::qWait(50);
        const QVariantList withMedia = toMap(rig.form->property("spec")).value(QStringLiteral("disks")).toList();
        QCOMPARE(withMedia.size(), 3);
        QCOMPARE(withMedia.at(1).toMap().value(QStringLiteral("path")).toString(), iso);
        QVERIFY(withMedia.at(1).toMap().value(QStringLiteral("cdrom")).toBool());
        QCOMPARE(withMedia.at(2).toMap().value(QStringLiteral("path")).toString(), drivers);
        QVERIFY(withMedia.at(2).toMap().value(QStringLiteral("readOnly")).toBool());
        delete rig.form;
    }

    void theWheelOverAComboScrollsTheFormAndNeverChangesTheChoice()
    {
        FormRig rig;
        QVERIFY(openForm(rig));
        // A short window so the fields really are taller than the viewport.
        rig.window.resize(400, 300);
        rig.form->setSize(QSizeF(400, 300));
        QTest::qWait(100);
        QQuickItem *firmware = field(rig, QStringLiteral("firmwareBox"));
        QQuickItem *scroll = field(rig, QStringLiteral("vmScroll"));
        QVERIFY(scroll);
        auto *flick = qvariant_cast<QQuickItem *>(scroll->property("contentItem"));
        QVERIFY(flick);
        QVERIFY2(flick->property("contentHeight").toDouble() > flick->property("height").toDouble(), "the form must be taller than its window for this test");
        // A scrollbar is always shown, so a long form is visibly scrollable.
        QVERIFY(field(rig, QStringLiteral("vmCreateButton"))->isVisible()); // Create sits below the scrolling fields
        // Bring the combo into view, then wheel over it.
        flick->setProperty("contentY", qMax(0.0, firmware->mapToItem(flick->property("contentItem").value<QQuickItem *>(), QPointF(0, 0)).y() - 20));
        QTest::qWait(50);
        const int before = firmware->property("currentIndex").toInt();
        const double yBefore = flick->property("contentY").toDouble();
        const QPointF position = firmware->mapToScene(QPointF(firmware->width() / 2, firmware->height() / 2));
        QWheelEvent event(position, rig.window.mapToGlobal(position), QPoint(), QPoint(0, -120), Qt::NoButton, Qt::NoModifier, Qt::NoScrollPhase, false);
        QCoreApplication::sendEvent(&rig.window, &event);
        QTest::qWait(50);
        QCOMPARE(firmware->property("currentIndex").toInt(), before);
        QVERIFY2(flick->property("contentY").toDouble() > yBefore, "the form must have scrolled instead");
        delete rig.form;
    }

    void networkDisplayFoldersAudioAndAdvancedChoicesReachTheSpec()
    {
        qputenv("XDG_RUNTIME_DIR", "/tmp/lavender-test-runtime");
        FormRig rig;
        QVERIFY(openForm(rig));
        field(rig, QStringLiteral("vmNameField"))->setProperty("text", QStringLiteral("lin"));
        field(rig, QStringLiteral("vmDiskField"))->setProperty("text", QStringLiteral("2"));
        field(rig, QStringLiteral("networkBox"))->setProperty("currentIndex", 2);
        field(rig, QStringLiteral("bridgeField"))->setProperty("text", QStringLiteral("br9"));
        QTest::qWait(50);
        QVERIFY2(problems(rig).contains(QStringLiteral("does not allow the bridge br9 (allowed: virbr0)")), qPrintable(problems(rig)));
        field(rig, QStringLiteral("bridgeField"))->setProperty("text", QStringLiteral("virbr0"));
        field(rig, QStringLiteral("displayBox"))->setProperty("currentIndex", 1);
        field(rig, QStringLiteral("vmFoldersArea"))->setProperty("text", QStringLiteral("/srv/data"));
        QTest::qWait(50);
        // virtiofsd is missing on the fake host.
        QVERIFY2(problems(rig).contains(QStringLiteral("Shared folders need virtiofsd: virtiofsd not installed")), qPrintable(problems(rig)));
        field(rig, QStringLiteral("vmFoldersArea"))->setProperty("text", QString());
        field(rig, QStringLiteral("vmAudioCheck"))->setProperty("checked", true);
        field(rig, QStringLiteral("advancedCheck"))->setProperty("checked", true);
        field(rig, QStringLiteral("pinningField"))->setProperty("text", QStringLiteral("2"));
        QTest::qWait(50);
        QVERIFY(problems(rig).contains(QStringLiteral("Pin every virtual CPU or none")));
        field(rig, QStringLiteral("pinningField"))->setProperty("text", QStringLiteral("2,3"));
        field(rig, QStringLiteral("hugepagesCheck"))->setProperty("checked", true);
        field(rig, QStringLiteral("iothreadsCheck"))->setProperty("checked", true);
        field(rig, QStringLiteral("machineBox"))->setProperty("currentIndex", 2);
        QTest::qWait(50);
        QVERIFY2(rig.form->property("valid").toBool(), qPrintable(problems(rig)));
        const QVariantMap spec = toMap(rig.form->property("spec"));
        QCOMPARE(spec.value(QStringLiteral("network")).toString(), QStringLiteral("BRIDGE"));
        QCOMPARE(spec.value(QStringLiteral("bridge")).toString(), QStringLiteral("virbr0"));
        QCOMPARE(spec.value(QStringLiteral("display")).toString(), QStringLiteral("VNC"));
        QCOMPARE(spec.value(QStringLiteral("machine")).toString(), QStringLiteral("pc"));
        QCOMPARE(spec.value(QStringLiteral("cpuPinning")).toList().size(), 2);
        QVERIFY(spec.value(QStringLiteral("hugepages")).toBool());
        QVERIFY(spec.value(QStringLiteral("iothreads")).toBool());
        QVERIFY(spec.contains(QStringLiteral("pipewireRuntimeDir")));
        delete rig.form;
    }

    static bool openRows(RowView &rig)
    {
        rig.controller.setSocketPath(rig.daemon.socketPath());
        rig.controller.refresh();
        if (!waitFor([&] { return rig.controller.model()->count() == 3; })) {
            return false;
        }
        rig.view = qobject_cast<QQuickItem *>(create(rig.engine, "import QtQuick\nimport Lavender.Containers 1.0\nContainersView {}", {{QStringLiteral("controller"), QVariant::fromValue(&rig.controller)}}));
        if (!rig.view) {
            return false;
        }
        host(rig.window, rig.view);
        QTest::qWait(100);
        return true;
    }

    static QList<QQuickItem *> visibleIn(QQuickItem *view, const QString &name)
    {
        QList<QQuickItem *> list;
        for (QQuickItem *item : allItems(view, name)) if (item->isVisible()) list << item;
        return list;
    }

    // Opens More on the nth row (web, dev, win).
    static void openMore(RowView &rig, int row)
    {
        QVERIFY(QMetaObject::invokeMethod(allItems(rig.view, QStringLiteral("moreButton")).at(row), "clicked"));
        QTest::qWait(50);
    }

    // The delegate of the row whose name label reads `name`.
    static QQuickItem *rowNamed(QQuickItem *view, const QString &name)
    {
        for (QQuickItem *label : allItems(view, QStringLiteral("nameLabel"))) {
            if (label->property("text").toString() != name) continue;
            for (QQuickItem *up = label->parentItem(); up; up = up->parentItem()) {
                if (up->inherits("QQuickRectangle") && up->property("confirming").isValid()) return up;
            }
        }
        return nullptr;
    }

    void aRefreshKeepsTheScrollPositionTheRowsAndTheirOpenQuestions()
    {
        RowView rig;
        for (int i = 1; i <= 6; ++i) {
            rig.daemon.addWorkload(rig.daemon.workload(QStringLiteral("x%1").arg(i), QStringLiteral("X%1").arg(i), QStringLiteral("ROOTLESS_PODMAN"), QString(64, QLatin1Char('0' + i)), QStringLiteral("exited")));
        }
        rig.controller.setSocketPath(rig.daemon.socketPath());
        rig.controller.refresh();
        QVERIFY(waitFor([&] { return rig.controller.model()->count() == 9; }));
        rig.view = qobject_cast<QQuickItem *>(create(rig.engine, "import QtQuick\nimport Lavender.Containers 1.0\nContainersView {}", {{QStringLiteral("controller"), QVariant::fromValue(&rig.controller)}}));
        QVERIFY(rig.view);
        host(rig.window, rig.view);
        rig.view->setSize(QSizeF(420, 320)); // a short window: the list must scroll
        QTest::qWait(150);
        QQuickItem *list = allItems(rig.view, QStringLiteral("workloadList")).first();
        QVERIFY(list->property("contentHeight").toDouble() > list->property("height").toDouble());
        QVERIFY(QMetaObject::invokeMethod(list, "positionViewAtIndex", Q_ARG(int, 6), Q_ARG(int, 0)));
        QTest::qWait(100);
        QVERIFY2(list->property("contentY").toDouble() > 100, qPrintable(QString::number(list->property("contentY").toDouble())));
        QQuickItem *row = rowNamed(rig.view, QStringLiteral("X6"));
        QVERIFY(row);
        // Open More, then a question on that row.
        QVERIFY(QMetaObject::invokeMethod(all(row, QStringLiteral("moreButton")).first(), "clicked"));
        QTest::qWait(50);
        QVERIFY(row->property("more").toBool());
        QVERIFY(QMetaObject::invokeMethod(all(row, QStringLiteral("removeButton")).first(), "clicked"));
        QTest::qWait(50);
        QCOMPARE(row->property("confirming").toString(), QStringLiteral("remove"));
        QTest::qWait(150); // opening the question scrolls the row into view; that settles first
        const double scrolled = list->property("contentY").toDouble();
        // The daemon changes things (a state, a new workload) and the view refreshes, as the poll does every few seconds.
        rig.daemon.setState(QStringLiteral("web"), QStringLiteral("paused"));
        rig.daemon.setState(QStringLiteral("x6"), QStringLiteral("running"));
        rig.daemon.addWorkload(rig.daemon.workload(QStringLiteral("x7"), QStringLiteral("X7"), QStringLiteral("ROOTLESS_PODMAN"), QString(64, QLatin1Char('7')), QStringLiteral("exited")));
        rig.controller.refresh();
        QVERIFY(waitFor([&] { return rig.controller.model()->count() == 10; }));
        QTest::qWait(200);
        QCOMPARE(list->property("contentY").toDouble(), scrolled);
        QQuickItem *after = rowNamed(rig.view, QStringLiteral("X6"));
        QCOMPARE(after, row); // the same row object, not a rebuilt one
        QCOMPARE(after->property("confirming").toString(), QStringLiteral("remove"));
        QVERIFY(after->property("more").toBool());
        QVERIFY(all(after, QStringLiteral("confirmLabel")).first()->isVisible());
        QCOMPARE(after->property("workloadState").toString(), QStringLiteral("running")); // and it did take the new state
        delete rig.view;
    }

    void forceStopAsksOneQuestionCancelFirstThenReportsTheRealOutcome()
    {
        RowView rig;
        rig.daemon.vmStopBehavior = QStringLiteral("ignore");
        QVERIFY(openRows(rig));
        // Rare actions are behind More: the row shows only the state changes, the viewers and More.
        QCOMPARE(visibleIn(rig.view, QStringLiteral("forceStopButton")).size(), 0);
        QCOMPARE(visibleIn(rig.view, QStringLiteral("removeButton")).size(), 0);
        QCOMPARE(visibleIn(rig.view, QStringLiteral("moreButton")).size(), 3);
        openMore(rig, 2);
        QCOMPARE(visibleIn(rig.view, QStringLiteral("forceStopButton")).size(), 1); // only the running VM
        const int before = rig.daemon.requests.size();
        QVERIFY(QMetaObject::invokeMethod(visibleIn(rig.view, QStringLiteral("forceStopButton")).first(), "clicked"));
        QTest::qWait(50);
        // One question: what changes, the recommendation, Cancel on the left, the risky button on the right.
        QCOMPARE(visibleIn(rig.view, QStringLiteral("confirmLabel")).size(), 1);
        QVERIFY(visibleIn(rig.view, QStringLiteral("confirmLabel")).first()->property("text").toString().contains(QStringLiteral("Unsaved work in the guest is lost")));
        QCOMPARE(visibleIn(rig.view, QStringLiteral("recommendLabel")).first()->property("text").toString(), QStringLiteral("We recommend Cancel."));
        QQuickItem *cancel = visibleIn(rig.view, QStringLiteral("cancelButton")).first();
        QQuickItem *danger = visibleIn(rig.view, QStringLiteral("confirmButton")).first();
        QVERIFY(cancel->mapToScene(QPointF(0, 0)).x() < danger->mapToScene(QPointF(0, 0)).x());
        QCOMPARE(visibleIn(rig.view, QStringLiteral("forceStopButton")).size(), 0); // the row's buttons make way for the question
        QCOMPARE(rig.daemon.requests.size(), before);
        // Cancel asks the daemon for nothing.
        QVERIFY(QMetaObject::invokeMethod(cancel, "clicked"));
        QTest::qWait(50);
        QCOMPARE(visibleIn(rig.view, QStringLiteral("confirmLabel")).size(), 0);
        QCOMPARE(rig.daemon.requests.size(), before);
        // Confirmed: the daemon is asked for the execution it reported, and the line says what happened.
        QVERIFY(QMetaObject::invokeMethod(visibleIn(rig.view, QStringLiteral("forceStopButton")).first(), "clicked"));
        QTest::qWait(50);
        QVERIFY(QMetaObject::invokeMethod(visibleIn(rig.view, QStringLiteral("confirmButton")).first(), "clicked"));
        QVERIFY(waitFor([&] { return rig.controller.lastResult() == QStringLiteral("Windows: Stopped"); }));
        QVERIFY(rig.daemon.requests.join(QLatin1Char('\n')).contains(QStringLiteral("compartment-force-stop win")));
        QCOMPARE(rig.controller.model()->data(rig.controller.model()->index(2, 0), WorkloadModel::WorkloadStateRole).toString(), QStringLiteral("shutoff"));
        delete rig.view;
    }

    void aStopTheGuestIgnoresShowsForceStopOnTheResultLineAndOpensTheQuestion()
    {
        RowView rig;
        rig.daemon.vmStopFails = QStringLiteral("Shutdown was requested, but the VM did not confirm it stopped. Refresh its status.");
        QVERIFY(openRows(rig));
        QVERIFY(QMetaObject::invokeMethod(visibleIn(rig.view, QStringLiteral("stopButton")).last(), "clicked"));
        QVERIFY(waitFor([&] { return rig.controller.lastResultIsError(); }));
        QTest::qWait(150);
        QCOMPARE(allItems(rig.view, QStringLiteral("resultLabel")).first()->property("text").toString(), QStringLiteral("Couldn't stop Windows. It didn't shut down."));
        QCOMPARE(visibleIn(rig.view, QStringLiteral("resultActionButton")).size(), 1);
        QCOMPARE(visibleIn(rig.view, QStringLiteral("resultActionButton")).first()->property("text").toString(), QStringLiteral("Force stop"));
        // The reason is under Details, closed until asked for.
        QVERIFY(!allItems(rig.view, QStringLiteral("resultDetailLabel")).first()->isVisible());
        QVERIFY(QMetaObject::invokeMethod(visibleIn(rig.view, QStringLiteral("resultDetailsButton")).first(), "clicked"));
        QTest::qWait(50);
        QVERIFY(allItems(rig.view, QStringLiteral("resultDetailLabel")).first()->property("text").toString().contains(QStringLiteral("did not confirm it stopped")));
        QVERIFY(allItems(rig.view, QStringLiteral("resultDetailLabel")).first()->isVisible());
        // The button leads to the existing one-question confirm on that row, with Cancel first.
        const int before = rig.daemon.requests.size();
        QVERIFY(QMetaObject::invokeMethod(visibleIn(rig.view, QStringLiteral("resultActionButton")).first(), "clicked"));
        QTest::qWait(100);
        QCOMPARE(visibleIn(rig.view, QStringLiteral("confirmLabel")).size(), 1);
        QVERIFY(visibleIn(rig.view, QStringLiteral("confirmLabel")).first()->property("text").toString().contains(QStringLiteral("Unsaved work in the guest is lost")));
        QQuickItem *cancel = visibleIn(rig.view, QStringLiteral("cancelButton")).first();
        QQuickItem *danger = visibleIn(rig.view, QStringLiteral("confirmButton")).first();
        QVERIFY(cancel->mapToScene(QPointF(0, 0)).x() < danger->mapToScene(QPointF(0, 0)).x());
        QCOMPARE(rig.daemon.requests.size(), before); // nothing is sent until the question is answered
        // Confirming powers it off.
        QVERIFY(QMetaObject::invokeMethod(danger, "clicked"));
        QVERIFY(waitFor([&] { return rig.daemon.requests.join(QLatin1Char('\n')).contains(QStringLiteral("compartment-force-stop win")); }));
        delete rig.view;
    }

    void aRefusedForceStopShowsItsReasonOnTheLineAndLeavesTheVmRunning()
    {
        RowView rig;
        rig.daemon.forceStopFails = QStringLiteral("Libvirt could not force-stop the VM: domain is not running.");
        QVERIFY(openRows(rig));
        openMore(rig, 2);
        QVERIFY(QMetaObject::invokeMethod(visibleIn(rig.view, QStringLiteral("forceStopButton")).first(), "clicked"));
        QTest::qWait(50);
        QVERIFY(QMetaObject::invokeMethod(visibleIn(rig.view, QStringLiteral("confirmButton")).first(), "clicked"));
        QVERIFY(waitFor([&] { return rig.controller.lastResultIsError(); }));
        QTest::qWait(100);
        QQuickItem *line = allItems(rig.view, QStringLiteral("resultLabel")).first();
        QVERIFY(line->isVisible());
        QCOMPARE(line->property("text").toString(), QStringLiteral("Couldn't force stop Windows: domain is not running."));
        QCOMPARE(rig.controller.model()->data(rig.controller.model()->index(2, 0), WorkloadModel::WorkloadStateRole).toString(), QStringLiteral("running"));
        delete rig.view;
    }

    void removingAWorkloadSaysItIsNotDeletedAndAVmOffersItsOwnDelete()
    {
        RowView rig;
        QVERIFY(openRows(rig));
        openMore(rig, 2);
        QCOMPARE(visibleIn(rig.view, QStringLiteral("deleteVmButton")).size(), 1);
        QCOMPARE(visibleIn(rig.view, QStringLiteral("deleteButton")).size(), 0);
        QVERIFY(QMetaObject::invokeMethod(visibleIn(rig.view, QStringLiteral("removeButton")).first(), "clicked"));
        QTest::qWait(50);
        const QString text = visibleIn(rig.view, QStringLiteral("confirmLabel")).first()->property("text").toString();
        QVERIFY2(text.contains(QStringLiteral("It is not deleted")) && text.contains(QStringLiteral("the VM and its disks stay where they are")), qPrintable(text));
        QCOMPARE(visibleIn(rig.view, QStringLiteral("recommendLabel")).size(), 0); // nothing is lost, so no warning
        delete rig.view;
    }

    void deletingAVmKeepsItsDisksByDefaultAndNeedsTheNameToDeleteThem()
    {
        RowView rig;
        QVERIFY(openRows(rig));
        openMore(rig, 2);
        QVERIFY(QMetaObject::invokeMethod(visibleIn(rig.view, QStringLiteral("deleteVmButton")).first(), "clicked"));
        QTest::qWait(50);
        QVERIFY(visibleIn(rig.view, QStringLiteral("confirmLabel")).first()->property("text").toString().contains(QStringLiteral("Its disks are kept unless you choose to delete them below")));
        QCOMPARE(visibleIn(rig.view, QStringLiteral("recommendLabel")).size(), 1);
        QQuickItem *confirm = visibleIn(rig.view, QStringLiteral("confirmButton")).first();
        QCOMPARE(confirm->property("text").toString(), QStringLiteral("Delete VM, keep its disks"));
        QVERIFY(confirm->property("enabled").toBool());
        QCOMPARE(visibleIn(rig.view, QStringLiteral("deleteNameField")).size(), 0);
        // Choosing to delete the disks too asks for the name, and the button says what it will do.
        visibleIn(rig.view, QStringLiteral("deleteDisksCheck")).first()->setProperty("checked", true);
        QTest::qWait(50);
        QCOMPARE(confirm->property("text").toString(), QStringLiteral("Delete VM and its disks"));
        QVERIFY(!confirm->property("enabled").toBool());
        visibleIn(rig.view, QStringLiteral("deleteNameField")).first()->setProperty("text", QStringLiteral("Windows"));
        QTest::qWait(50);
        QVERIFY(confirm->property("enabled").toBool());
        // Cancel clears the choice, so the next time starts from keeping the disks again.
        QVERIFY(QMetaObject::invokeMethod(visibleIn(rig.view, QStringLiteral("cancelButton")).first(), "clicked"));
        QTest::qWait(50);
        QVERIFY(QMetaObject::invokeMethod(visibleIn(rig.view, QStringLiteral("deleteVmButton")).first(), "clicked"));
        QTest::qWait(50);
        QVERIFY(!visibleIn(rig.view, QStringLiteral("deleteDisksCheck")).first()->property("checked").toBool());
        delete rig.view;
    }

    void deletingAContainerNeedsItsNameTypedAndAVmNeverOffersContainerDeletion()
    {
        RowView rig;
        QVERIFY(openRows(rig));
        openMore(rig, 0);
        openMore(rig, 1);
        openMore(rig, 2);
        QCOMPARE(visibleIn(rig.view, QStringLiteral("deleteButton")).size(), 2); // the two containers, not the VM
        QVERIFY(QMetaObject::invokeMethod(visibleIn(rig.view, QStringLiteral("deleteButton")).first(), "clicked"));
        QTest::qWait(50);
        const QString text = visibleIn(rig.view, QStringLiteral("confirmLabel")).first()->property("text").toString();
        QVERIFY2(text.contains(QStringLiteral("Folders you shared with it are not touched")) && text.contains(QStringLiteral("Type its name to confirm")), qPrintable(text));
        QQuickItem *confirm = visibleIn(rig.view, QStringLiteral("confirmButton")).first();
        QVERIFY(!confirm->property("enabled").toBool());
        visibleIn(rig.view, QStringLiteral("deleteNameField")).first()->setProperty("text", QStringLiteral("web"));
        QTest::qWait(50);
        QVERIFY(!confirm->property("enabled").toBool()); // case matters
        visibleIn(rig.view, QStringLiteral("deleteNameField")).first()->setProperty("text", QStringLiteral("Web"));
        QTest::qWait(50);
        QVERIFY(confirm->property("enabled").toBool());
        delete rig.view;
    }

    void emulationShowsAPlainSlownessWarningAndNativeDoesNot()
    {
        FormRig rig;
        QVERIFY(openForm(rig));
        QVERIFY(!field(rig, QStringLiteral("performanceWarning"))->isVisible());
        field(rig, QStringLiteral("archBox"))->setProperty("currentIndex", 1);
        QTest::qWait(50);
        QVERIFY(field(rig, QStringLiteral("performanceWarning"))->isVisible());
        QVERIFY2(field(rig, QStringLiteral("performanceWarning"))->property("text").toString().contains(QStringLiteral("different architecture from this computer (x86_64)")), qPrintable(field(rig, QStringLiteral("performanceWarning"))->property("text").toString()));
        field(rig, QStringLiteral("archBox"))->setProperty("currentIndex", 0);
        field(rig, QStringLiteral("accelBox"))->setProperty("currentIndex", 1);
        QTest::qWait(50);
        QVERIFY(field(rig, QStringLiteral("performanceWarning"))->isVisible());
        QVERIFY(field(rig, QStringLiteral("performanceWarning"))->property("text").toString().contains(QStringLiteral("Emulation was chosen")));
        delete rig.form;
    }

    void withoutKvmTheWarningNamesTheProbesReason()
    {
        FormRig rig;
        rig.daemon.kvmAvailable = false;
        QVERIFY(openForm(rig));
        QVERIFY(field(rig, QStringLiteral("performanceWarning"))->isVisible());
        QVERIFY(field(rig, QStringLiteral("performanceWarning"))->property("text").toString().contains(QStringLiteral("Hardware acceleration is not available here (/dev/kvm does not exist)")));
        delete rig.form;
    }

    void aFailedActionShowsTheDaemonsReasonInTheView()
    {
        FakeDaemon daemon;
        daemon.failingId = QStringLiteral("web");
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        QQuickWindow window;
        QQmlEngine engine;
        auto *view = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nContainersView {}", {{QStringLiteral("controller"), QVariant::fromValue(&controller)}}));
        QVERIFY(view);
        host(window, view);
        QTest::qWait(100);
        QQuickItem *stop = nullptr;
        for (QQuickItem *item : allItems(view, QStringLiteral("stopButton"))) {
            if (item->isVisible() && !stop) stop = item;
        }
        QVERIFY(stop);
        QVERIFY(QMetaObject::invokeMethod(stop, "clicked"));
        QVERIFY(waitFor([&] { return controller.lastResultIsError(); }));
        QTest::qWait(100);
        QQuickItem *label = allItems(view, QStringLiteral("resultLabel")).first();
        QVERIFY(label->isVisible());
        QVERIFY(label->property("text").toString().contains(QStringLiteral("podman: boom")));
        delete view;
    }

    void aDaemonThatIsNotRunningGetsItsOwnBanner()
    {
        ContainersController controller;
        controller.setSocketPath(QStringLiteral("/nonexistent/agent.sock"));
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.serviceDown(); }));
        QQuickWindow window;
        QQmlEngine engine;
        auto *view = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nContainersView {}", {{QStringLiteral("controller"), QVariant::fromValue(&controller)}}));
        QVERIFY(view);
        host(window, view);
        QTest::qWait(100);
        QQuickItem *banner = allItems(view, QStringLiteral("banner")).first();
        QVERIFY(banner->isVisible());
        QVERIFY(banner->property("text").toString().startsWith(QStringLiteral("The environments service is not running")));
        QVERIFY(!allItems(view, QStringLiteral("emptyLabel")).first()->isVisible());
        delete view;
    }

    void isolationShowsProvenAndNotProvenAndNeverMoreThanTheDaemonSaid()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        QSignalSpy spy(&controller, &ContainersController::isolationChanged);
        controller.loadIsolation(QStringLiteral("web"));
        QVERIFY(waitFor([&] { return controller.isolation().value(QStringLiteral("type")).toString() == QStringLiteral("panel"); }));

        QQuickWindow window;
        QQmlEngine engine;
        auto *view = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nIsolationView {}", {{QStringLiteral("panel"), controller.isolation()}}));
        QVERIFY(view);
        host(window, view);
        QTest::qWait(100);
        const auto claims = allItems(view, QStringLiteral("claimLabel"));
        QCOMPARE(claims.size(), 3);
        QString all;
        for (QQuickItem *claim : claims) {
            const QString text = claim->property("text").toString();
            QVERIFY2(text.contains(QStringLiteral("not proven")), qPrintable(text));
            all += text;
        }
        QCOMPARE(allItems(view, QStringLiteral("residualLabel")).size(), 1);
        const QString note = allItems(view, QStringLiteral("noteLabel")).first()->property("text").toString();
        QVERIFY(note.contains(QStringLiteral("not claimed")));
        for (const QString &banned : {QStringLiteral("secure"), QStringLiteral("sandboxed"), QStringLiteral("safe")}) {
            QVERIFY2(!all.toLower().contains(banned), qPrintable(banned));
        }
        delete view;

        controller.loadIsolation(QStringLiteral("win"));
        QVERIFY(waitFor([&] { return controller.isolation().value(QStringLiteral("type")).toString() == QStringLiteral("panel") && controller.isolation().value(QStringLiteral("claims")).toList().size() > 0; }));
        auto *vm = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nIsolationView {}", {{QStringLiteral("panel"), controller.isolation()}}));
        QVERIFY(vm);
        host(window, vm);
        QTest::qWait(100);
        int proven = 0;
        for (QQuickItem *claim : allItems(vm, QStringLiteral("claimLabel"))) {
            proven += claim->property("text").toString().contains(QStringLiteral(": proven"));
        }
        QCOMPARE(proven, 1);
        delete vm;
    }

    void whatItCanReachIsBuiltOnlyFromWhatTheDaemonReported()
    {
        auto reach = [&](const QString &kind, const QStringList &authorities) {
            QVariantList residual;
            for (const QString &name : authorities) residual << QVariantMap{{QStringLiteral("authority"), name}, {QStringLiteral("planned"), false}, {QStringLiteral("text"), name}};
            QVariantMap panel{{QStringLiteral("type"), QStringLiteral("panel")}, {QStringLiteral("kind"), kind}, {QStringLiteral("claims"), QVariantList()},
                              {QStringLiteral("residual"), residual}, {QStringLiteral("note"), QStringLiteral("n")}};
            QQuickWindow window;
            QQmlEngine engine;
            auto *view = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nIsolationView {}", {{QStringLiteral("panel"), panel}}));
            QStringList lines;
            if (view) {
                host(window, view);
                QTest::qWait(50);
                for (QQuickItem *item : allItems(view, QStringLiteral("reachLine"))) lines << item->property("text").toString();
                delete view;
            }
            return lines;
        };
        // A plain container: its sharing is not read, so nothing is claimed.
        const QStringList plain = reach(QStringLiteral("ROOTLESS_PODMAN"), {QStringLiteral("SHARED_HOST_KERNEL")});
        QCOMPARE(plain.size(), 5);
        for (const QString &line : plain) QVERIFY2(line.endsWith(QStringLiteral("Not reported by the daemon")), qPrintable(line));
        // An integrated container whose configuration was read: what it shares is listed and what it does not is stated.
        const QStringList shared = reach(QStringLiteral("INTEGRATED_CONTAINER"), {QStringLiteral("SHARED_HOME_DIRECTORY"), QStringLiteral("SHARED_DISPLAY_SOCKET"), QStringLiteral("HOST_GPU_DRI")});
        QCOMPARE(shared.at(0), QStringLiteral("Files: Your home folder"));
        QCOMPARE(shared.at(1), QStringLiteral("Screen: Shows its windows on the desktop"));
        QCOMPARE(shared.at(2), QStringLiteral("Sound: No sound"));
        QCOMPARE(shared.at(3), QStringLiteral("Devices: The graphics card"));
        QCOMPARE(shared.at(4), QStringLiteral("Network: Its own network, kept apart from this computer's"));
        // If its configuration could not be read, nothing may be ruled out.
        const QStringList unverified = reach(QStringLiteral("INTEGRATED_CONTAINER"), {QStringLiteral("HOST_INTEGRATION_UNVERIFIED")});
        for (const QString &line : unverified) QVERIFY2(line.endsWith(QStringLiteral("Not reported by the daemon")), qPrintable(line));
    }

    void anUnavailablePanelSaysWhyAndShowsNoClaims()
    {
        QQuickWindow window;
        QQmlEngine engine;
        auto *view = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nIsolationView {}",
                                                       {{QStringLiteral("panel"), QVariantMap{{QStringLiteral("type"), QStringLiteral("unavailable")}, {QStringLiteral("reason"), QStringLiteral("libvirt is not reachable")}}}}));
        QVERIFY(view);
        host(window, view);
        QTest::qWait(50);
        QCOMPARE(allItems(view, QStringLiteral("claimLabel")).size(), 0);
        QCOMPARE(allItems(view, QStringLiteral("unavailableLabel")).first()->property("text").toString(), QStringLiteral("libvirt is not reachable"));
        delete view;
    }

    void theCreateFormListsWhatTheContainerWillShare()
    {
        QQuickWindow window;
        QQmlEngine engine;
        auto *form = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nCreateContainerForm {}"));
        QVERIFY(form);
        host(window, form);
        QTest::qWait(50);
        QVERIFY(!form->property("valid").toBool());
        QVERIFY(allItems(form, QStringLiteral("sharingLabel")).first()->property("text").toString().contains(QStringLiteral("shares nothing")));
        allItems(form, QStringLiteral("nameField")).first()->setProperty("text", QStringLiteral("dev"));
        allItems(form, QStringLiteral("imageField")).first()->setProperty("text", QStringLiteral("fedora:latest"));
        allItems(form, QStringLiteral("displayCheck")).first()->setProperty("checked", true);
        allItems(form, QStringLiteral("homeBox")).first()->setProperty("currentIndex", 1);
        allItems(form, QStringLiteral("memoryField")).first()->setProperty("text", QStringLiteral("2048"));
        allItems(form, QStringLiteral("cpusField")).first()->setProperty("text", QStringLiteral("1.5"));
        allItems(form, QStringLiteral("foldersArea")).first()->setProperty("text", QStringLiteral("/srv/data\n\n/home/u/src"));
        QTest::qWait(50);
        QVERIFY(form->property("valid").toBool());
        const QVariantMap spec = toMap(form->property("spec"));
        QCOMPARE(spec.value(QStringLiteral("home")).toString(), QStringLiteral("READ_ONLY"));
        QCOMPARE(spec.value(QStringLiteral("pull")).toString(), QStringLiteral("NEVER"));
        QCOMPARE(spec.value(QStringLiteral("limits")).toMap().value(QStringLiteral("memoryMiB")).toInt(), 2048);
        QCOMPARE(spec.value(QStringLiteral("limits")).toMap().value(QStringLiteral("cpus")).toDouble(), 1.5);
        const QVariantList folders = spec.value(QStringLiteral("folders")).toList();
        QCOMPARE(folders.size(), 2);
        QCOMPARE(folders.at(0).toMap().value(QStringLiteral("hostPath")).toString(), QStringLiteral("/srv/data"));
        QVERIFY(folders.at(0).toMap().value(QStringLiteral("readOnly")).toBool());
        QVERIFY(spec.value(QStringLiteral("display")).toBool());
        const QString sharing = allItems(form, QStringLiteral("sharingLabel")).first()->property("text").toString();
        QVERIFY(sharing.contains(QStringLiteral("your display")) && sharing.contains(QStringLiteral("home folder (read only)")));
        QSignalSpy submitted(form, SIGNAL(submitted(QVariant)));
        QVERIFY(QMetaObject::invokeMethod(allItems(form, QStringLiteral("createButton")).first(), "clicked"));
        QCOMPARE(submitted.count(), 1);
        delete form;
    }

    void theColumnHeadersSortTheTableAndTheToolbarAsksBeforeAnythingRisky()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.stopPolling();

        QQuickWindow window;
        QQmlEngine engine;
        auto *page = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nEnvironmentsPage {}", {{QStringLiteral("manager"), QVariant::fromValue(&controller)}}));
        QVERIFY(page);
        host(window, page);
        QTest::qWait(100);

        const auto firstName = [&] { return controller.filteredModel()->data(controller.filteredModel()->index(0, 0), WorkloadModel::NameRole).toString(); };
        // By name, A to Z, to begin with; the same header again turns it around.
        QCOMPARE(firstName(), QStringLiteral("Dev"));
        auto *byName = allItems(page, QStringLiteral("header_name")).value(0);
        QVERIFY(byName);
        QVERIFY(QMetaObject::invokeMethod(byName, "clicked"));
        QVERIFY(waitFor([&] { return firstName() == QStringLiteral("Windows"); }));

        // The redesigned table exposes these daemon-derived category columns in both menus.
        auto *filter = controller.filteredModel();
        for (const QString &key : {QStringLiteral("provider"), QStringLiteral("isolation"), QStringLiteral("environmentKind")}) {
            filter->setGroupBy(key);
            QCOMPARE(filter->groupBy(), key);
            QVERIFY(!filter->data(filter->index(0, 0), Qt::UserRole + 200).toString().isEmpty());
            filter->setSortBy(key);
            QCOMPARE(filter->sortBy(), key);
        }
        filter->setGroupBy(QStringLiteral("none"));
        filter->setSortBy(QStringLiteral("name"));

        // Force stop is asked as a question first, Cancel on the left, and nothing is sent until it is confirmed.
        for (QQuickItem *row : allItems(page, QStringLiteral("tableRow"))) {
            if (row->property("name").toString() == QStringLiteral("Web")) QVERIFY(QMetaObject::invokeMethod(row, "clicked"));
        }
        QVERIFY(waitFor([&] { return allItems(page, QStringLiteral("toolbarDetails")).first()->isEnabled(); }));
        QVERIFY(!allItems(page, QStringLiteral("confirmBar")).first()->isVisible());
        const int before = daemon.requests.size();
        QVERIFY(allItems(page, QStringLiteral("environmentToolbar")).first()->setProperty("confirming", QStringLiteral("force")));
        QVERIFY(waitFor([&] { return allItems(page, QStringLiteral("confirmBar")).first()->isVisible(); }));
        QCOMPARE(daemon.requests.size(), before);
        QVERIFY(QMetaObject::invokeMethod(allItems(page, QStringLiteral("cancelButton")).first(), "clicked"));
        QVERIFY(waitFor([&] { return !allItems(page, QStringLiteral("confirmBar")).first()->isVisible(); }));
        QCOMPARE(daemon.requests.size(), before);
        delete page;
    }

    void theStatusBarCountsStatesAndTheActivityTabRemembersWhatWasAsked()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.stopPolling();

        QQuickWindow window;
        QQmlEngine engine;
        auto *page = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nEnvironmentsPage {}", {{QStringLiteral("manager"), QVariant::fromValue(&controller)}}));
        QVERIFY(page);
        host(window, page);
        QTest::qWait(100);

        const QString summary = allItems(page, QStringLiteral("statusSummary")).first()->property("text").toString();
        QVERIFY2(summary.startsWith(QStringLiteral("3 environments")), qPrintable(summary));
        QVERIFY2(summary.contains(QStringLiteral("2 running")), qPrintable(summary));

        // Providers: one line per kind the daemon reported, and the host's evidence once the panel is opened.
        QVERIFY(!allItems(page, QStringLiteral("providersPanel")).first()->isVisible());
        QVERIFY(QMetaObject::invokeMethod(allItems(page, QStringLiteral("providersToggle")).first(), "clicked"));
        QVERIFY(waitFor([&] { return allItems(page, QStringLiteral("providersPanel")).first()->isVisible(); }));
        QCOMPARE(allItems(page, QStringLiteral("providerLine")).size(), 3);
        QVERIFY(waitFor([&] { return !allItems(page, QStringLiteral("hostCapability")).isEmpty(); }));

        // Nothing was asked yet; then a start is, and the result lands in that environment's activity, not another's.
        QVERIFY(controller.activityFor(QStringLiteral("dev")).isEmpty());
        controller.perform(QStringLiteral("dev"), QStringLiteral("start"));
        QVERIFY(waitFor([&] { return controller.activityFor(QStringLiteral("dev")).size() >= 2; }));
        QVERIFY(controller.activityFor(QStringLiteral("web")).isEmpty());
        const QVariantMap newest = controller.activityFor(QStringLiteral("dev")).first().toMap();
        QVERIFY(!newest.value(QStringLiteral("time")).toString().isEmpty());

        for (QQuickItem *row : allItems(page, QStringLiteral("tableRow"))) {
            if (row->property("name").toString() == QStringLiteral("Dev")) QVERIFY(QMetaObject::invokeMethod(row, "clicked"));
        }
        QVERIFY(waitFor([&] { return allItems(page, QStringLiteral("toolbarDetails")).first()->isEnabled(); }));
        QVERIFY(QMetaObject::invokeMethod(allItems(page, QStringLiteral("toolbarDetails")).first(), "clicked"));
        QVERIFY(waitFor([&] { return !allItems(page, QStringLiteral("activityTab")).isEmpty(); }));
        QVERIFY(QMetaObject::invokeMethod(allItems(page, QStringLiteral("activityTab")).first(), "clicked"));
        QVERIFY(waitFor([&] { return !allItems(page, QStringLiteral("activityLine")).isEmpty(); }));
        delete page;
    }

    void guidedCreationStartsWithLiveKindChoices()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setUiMode(QStringLiteral("simple"));
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.connected(); }));
        controller.stopPolling();
        QQmlEngine engine;
        QQuickWindow window;
        auto *page = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nEnvironmentsPage {}",
                                                       {{"manager", QVariant::fromValue(&controller)}}));
        QVERIFY(page);
        host(window, page);
        QTest::qWait(100);
        QVERIFY(QMetaObject::invokeMethod(allItems(page, QStringLiteral("createEnvironment")).value(0), "clicked"));
        const auto item = [&](const QString &name) -> QQuickItem * {
            for (QQuickItem *i : allItems(page, name)) if (i->isVisible()) return i;
            return nullptr;
        };
        QVERIFY(waitFor([&] { return item("family_vm") && item("family_container") && item("questionText"); }));
        QVERIFY(QMetaObject::invokeMethod(item("family_vm"), "clicked"));
        QVERIFY(waitFor([&] { return item("choice_operating-system") != nullptr; }));
        QVERIFY(!item("choice_cli-toolbox"));
        QVERIFY(!item("choice_linux-app")); // This choice promises separate app windows, which a VM cannot provide.
        QVERIFY(QMetaObject::invokeMethod(item("family_container"), "clicked"));
        QVERIFY(waitFor([&] { return item("choice_cli-toolbox") != nullptr; }));
        QVERIFY(!item("choice_operating-system"));
        QVERIFY(!daemon.requests.join('\n').contains(QStringLiteral("integrated-create")));
        QVERIFY(!daemon.requests.join('\n').contains(QStringLiteral("vm-define")));
        delete page;
    }

    // The owner's two creation screenshots, through the Manager's New environment entry point. libvirt (session) is the only provider that
    // can run a whole operating system here (the fake daemon's system connection is denied), so every requested choice it cannot meet must be named
    // with its own alternatives, and none of them may be changed unless the person picks it.
    void severalBlockedChoicesAreAllShownWithTheirOwnAlternatives()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setUiMode(QStringLiteral("simple"));
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.connected(); }));
        controller.stopPolling();

        QQuickWindow window;
        QQmlEngine engine;
        auto *page = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nEnvironmentsPage {}", {{QStringLiteral("manager"), QVariant::fromValue(&controller)}}));
        QVERIFY(page);
        host(window, page);
        QTest::qWait(100);
        QVERIFY(QMetaObject::invokeMethod(allItems(page, QStringLiteral("createEnvironment")).value(0), "clicked"));
        const auto item = [&](const QString &name) -> QQuickItem * {
            waitFor([&] { for (QQuickItem *i : allItems(page, name)) if (i->isVisible()) return true; return false; });
            for (QQuickItem *i : allItems(page, name)) if (i->isVisible()) return i;
            return nullptr;
        };
        const auto absent = [&](const QString &name) { for (QQuickItem *i : allItems(page, name)) if (i->isVisible()) return false; return true; };
        QVERIFY(item(QStringLiteral("planCreatePage")));
        auto *wizard = item(QStringLiteral("planCreatePage"));
        QVERIFY(waitFor([&] { return !wizard->property("plan").toMap().value("candidates").toList().isEmpty(); }));
        // The folder-sharing evidence (virtiofs) is missing in this fixture, so read-only or writable folders are not on offer either.
        QVERIFY(waitFor([&] { return controller.providers().value("loaded").toBool(); }));

        QVariantMap screenshot{{"workload", "operating-system"}, {"os", "linux"}, {"display", "full-desktop"}, {"files", "home"},
                               {"network", "host"}, {"devices", QVariantList{}}, {"trust", "untrusted"}};
        wizard->setProperty("answers", screenshot);
        QVERIFY(item("conflictText"));
        // The actual providers: the session one is available, the system one says why it is not.
        QVERIFY(waitFor([&] { const QString s = item("osProviderStatus")->property("text").toString(); return s.contains("libvirt (session) — Available") && s.contains("libvirt (system) — Authorization failed: access denied by policy"); }));
        // This host has neither virtiofsd nor a bridge helper, and the reasons say exactly that instead of "cannot".
        QVERIFY(waitFor([&] { return item("blockerReason_files")->property("text").toString().contains("libvirt (session) needs virtiofsd"); }));
        QVERIFY(item("blockerReason_files")->property("text").toString().contains("to reach your home folder"));
        QVERIFY(item("blockerReason_network")->property("text").toString().contains("libvirt (session) needs a QEMU bridge helper"));
        QVERIFY(item("blockerReason_network")->property("text").toString().contains("to reach services on this computer"));
        QVERIFY(absent("conflictBlocker_display"));
        QVERIFY(item("alternative_files_none"));
        QVERIFY(item("alternative_network_none"));
        QVERIFY(item("alternative_network_internet"));
        QVERIFY(absent("alternative_files_home"));
        // Nothing was weakened for the person.
        QCOMPARE(wizard->property("answers").toMap().value("files").toString(), QStringLiteral("home"));
        QCOMPARE(wizard->property("answers").toMap().value("network").toString(), QStringLiteral("host"));
        QCOMPARE(wizard->property("plan").toMap().value("status").toString(), QStringLiteral("conflict"));
        QVERIFY(wizard->property("plan").toMap().value("provider").toString().isEmpty());

        // Choosing one alternative changes only that answer; the other blocker stays, and so does the trust choice.
        QVERIFY(QMetaObject::invokeMethod(item("alternative_files_none"), "clicked"));
        QVERIFY(waitFor([&] { return absent("conflictBlocker_files"); }));
        QCOMPARE(wizard->property("answers").toMap().value("network").toString(), QStringLiteral("host"));
        QCOMPARE(wizard->property("answers").toMap().value("trust").toString(), QStringLiteral("untrusted"));
        QVERIFY(item("conflictBlocker_network"));

        // The second screenshot: app windows asked for as well, so three choices are blocked at once.
        screenshot.insert("display", "app-window");
        wizard->setProperty("answers", screenshot);
        QVERIFY(item("conflictBlocker_display"));
        QVERIFY(item("conflictBlocker_files"));
        QVERIFY(item("conflictBlocker_network"));
        QVERIFY(item("blockerReason_display")->property("text").toString().contains("individual app windows"));
        QVERIFY(item("alternative_display_full-desktop"));
        QVERIFY(item("alternative_display_none"));
        QVERIFY(absent("alternative_display_app-window"));
        QCOMPARE(wizard->property("answers").toMap().value("display").toString(), QStringLiteral("app-window"));
        QVERIFY(waitFor([&] { return item("osProviderStatus")->property("text").toString().contains("libvirt (system)"); }));

        // None of this created, enrolled, started or stopped anything.
        const QString log = daemon.requests.join('\n');
        for (const QString &verb : {QStringLiteral("integrated-create"), QStringLiteral("vm-define"), QStringLiteral("enroll"), QStringLiteral("compartment-start"), QStringLiteral("compartment-stop")})
            QVERIFY2(!log.contains(verb), qPrintable(verb));
        delete page;
    }

    // The same two screenshots on a host that has virtiofsd and a QEMU bridge helper: whole home and host services are composed from
    // them, so the first one is simply ready as asked, and the second is blocked by the display alone, with nothing else weakened.
    void wholeHomeAndHostServicesWorkWhenTheHostHasVirtiofsAndABridgeHelper()
    {
        FakeDaemon daemon;
        daemon.virtiofsAvailable = true;
        daemon.bridgeHelperAvailable = true;
        ContainersController controller;
        controller.setUiMode(QStringLiteral("simple"));
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.connected(); }));
        controller.stopPolling();

        QQuickWindow window;
        QQmlEngine engine;
        auto *page = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nEnvironmentsPage {}", {{QStringLiteral("manager"), QVariant::fromValue(&controller)}}));
        QVERIFY(page);
        host(window, page);
        QTest::qWait(100);
        QVERIFY(QMetaObject::invokeMethod(allItems(page, QStringLiteral("createEnvironment")).value(0), "clicked"));
        const auto item = [&](const QString &name) -> QQuickItem * {
            waitFor([&] { for (QQuickItem *i : allItems(page, name)) if (i->isVisible()) return true; return false; });
            for (QQuickItem *i : allItems(page, name)) if (i->isVisible()) return i;
            return nullptr;
        };
        const auto absent = [&](const QString &name) { for (QQuickItem *i : allItems(page, name)) if (i->isVisible()) return false; return true; };
        QVERIFY(item(QStringLiteral("planCreatePage")));
        auto *wizard = item(QStringLiteral("planCreatePage"));
        QVERIFY(waitFor([&] { return controller.providers().value("loaded").toBool() && controller.capabilities().value("host").toMap().contains("VIRTIOFS"); }));

        // Screenshot 1: a whole Linux OS, its own full desktop, the whole home folder, host services.
        QVariantMap screenshot{{"workload", "operating-system"}, {"os", "linux"}, {"display", "full-desktop"}, {"files", "home"},
                               {"network", "host"}, {"devices", QVariantList{}}, {"trust", "untrusted"}};
        wizard->setProperty("answers", screenshot);
        QVERIFY(waitFor([&] { return wizard->property("plan").toMap().value("status").toString() == QStringLiteral("ready"); }));
        QCOMPARE(wizard->property("plan").toMap().value("provider").toString(), QStringLiteral("libvirt-session"));
        QCOMPARE(wizard->property("plan").toMap().value("create").toString(), QStringLiteral("vm"));
        QVERIFY(absent("conflictBox"));
        // Exactly what was asked, nothing weakened and the trust choice kept.
        const QVariantMap answers = wizard->property("answers").toMap();
        QCOMPARE(answers.value("files").toString(), QStringLiteral("home"));
        QCOMPARE(answers.value("network").toString(), QStringLiteral("host"));
        QCOMPARE(answers.value("display").toString(), QStringLiteral("full-desktop"));
        QCOMPARE(answers.value("trust").toString(), QStringLiteral("untrusted"));

        // Read only is its own choice.
        screenshot.insert("files", "home-read");
        wizard->setProperty("answers", screenshot);
        QVERIFY(waitFor([&] { return wizard->property("plan").toMap().value("status").toString() == QStringLiteral("ready")
                                     && wizard->property("plan").toMap().value("requirements").toMap().value("files").toMap().value("value").toString() == QStringLiteral("home-read"); }));
        screenshot.insert("files", "home");

        // Screenshot 2: app windows. Only the display blocks; whole home and host services are not offered as things to drop.
        screenshot.insert("display", "app-window");
        wizard->setProperty("answers", screenshot);
        QVERIFY(item("conflictBox"));
        QVERIFY(item("conflictBlocker_display"));
        QVERIFY(absent("conflictBlocker_files"));
        QVERIFY(absent("conflictBlocker_network"));
        QVERIFY(item("blockerReason_display")->property("text").toString().contains("individual app windows"));
        QVERIFY(item("alternative_display_full-desktop"));
        QCOMPARE(wizard->property("answers").toMap().value("files").toString(), QStringLiteral("home"));
        QCOMPARE(wizard->property("answers").toMap().value("network").toString(), QStringLiteral("host"));
        QCOMPARE(wizard->property("answers").toMap().value("display").toString(), QStringLiteral("app-window"));
        QCOMPARE(wizard->property("answers").toMap().value("trust").toString(), QStringLiteral("untrusted"));

        // Looking at all this created, enrolled, started or stopped nothing.
        const QString log = daemon.requests.join('\n');
        for (const QString &verb : {QStringLiteral("integrated-create"), QStringLiteral("vm-define"), QStringLiteral("enroll"), QStringLiteral("compartment-start"), QStringLiteral("compartment-stop")})
            QVERIFY2(!log.contains(verb), qPrintable(verb));
        delete page;
    }

    // A system VM combines whole-home sharing and SPICE sound. The review discloses the mapping and audio route;
    // a headless request is not silently changed and offers the session alternative.
    void aSystemProviderExplainsSharedHomeAndSpiceSoundBeforeCreate()
    {
        FakeDaemon daemon;
        daemon.virtiofsAvailable = true;
        daemon.bridgeHelperAvailable = true;
        daemon.systemStatus = QStringLiteral("AVAILABLE");
        ContainersController controller;
        controller.setUiMode(QStringLiteral("advanced"));
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.connected(); }));
        controller.stopPolling();

        QQuickWindow window;
        QQmlEngine engine;
        auto *page = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nEnvironmentsPage {}", {{QStringLiteral("manager"), QVariant::fromValue(&controller)}}));
        QVERIFY(page);
        host(window, page);
        QTest::qWait(100);
        QVERIFY(QMetaObject::invokeMethod(allItems(page, QStringLiteral("createEnvironment")).value(0), "clicked"));
        const auto item = [&](const QString &name) -> QQuickItem * {
            waitFor([&] { for (QQuickItem *i : allItems(page, name)) if (i->isVisible()) return true; return false; });
            for (QQuickItem *i : allItems(page, name)) if (i->isVisible()) return i;
            return nullptr;
        };
        const auto absent = [&](const QString &name) { for (QQuickItem *i : allItems(page, name)) if (i->isVisible()) return false; return true; };
        QVERIFY(item(QStringLiteral("planCreatePage")));
        auto *wizard = item(QStringLiteral("planCreatePage"));
        QVERIFY(waitFor([&] { return controller.providers().value("loaded").toBool() && controller.capabilities().value("host").toMap().contains("VIRTIOFS"); }));

        const QVariantMap asked{{"workload", "operating-system"}, {"os", "linux"}, {"display", "full-desktop"}, {"files", "home"},
                                {"network", "internet"}, {"devices", QVariantList{QStringLiteral("sound")}}, {"trust", "untrusted"}};
        wizard->setProperty("answers", asked);
        wizard->setProperty("chosenProvider", QStringLiteral("libvirt-system"));
        QVERIFY(waitFor([&] { return wizard->property("plan").toMap().value("status").toString() == QStringLiteral("ready"); }));
        const QVariantMap plan = wizard->property("plan").toMap();
        QCOMPARE(plan.value("provider").toString(), QStringLiteral("libvirt-system"));
        QCOMPARE(wizard->property("answers").toMap(), asked);
        const QString warnings = QString::fromUtf8(QJsonDocument::fromVariant(plan.value("warnings")).toJson());
        QVERIFY2(warnings.contains("SPICE") && warnings.contains("desktop account"), qPrintable(warnings));
        QVERIFY(!daemon.requests.join('\n').contains(QStringLiteral("vm-define")));
        // Headless sound cannot use the SPICE display route; the answers remain unchanged.
        QVariantMap headless = asked;
        headless.insert("display", "none");
        wizard->setProperty("answers", headless);
        QVERIFY(waitFor([&] { return wizard->property("plan").toMap().value("status").toString() == QStringLiteral("invalid"); }));
        QVERIFY(!item(QStringLiteral("planCreate"))->isEnabled());
        QCOMPARE(wizard->property("answers").toMap(), headless);
        QVERIFY(item(QStringLiteral("providerAlternatives")));
        QVERIFY(QMetaObject::invokeMethod(item(QStringLiteral("useProvider_libvirt-session")), "clicked"));
        QVERIFY(waitFor([&] { return wizard->property("plan").toMap().value("status").toString() == QStringLiteral("ready"); }));
        QCOMPARE(wizard->property("answers").toMap(), headless);
        delete page;
    }

    // Tracker #1016 section 3: New environment opens the decision flow. Opening it only reads; Simple asks one open question at a
    // time, and Create sends what the plan says.
    void theManagerOffersNewEnvironmentAndOpeningItCreatesOrEnrollsNothing()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setUiMode(QStringLiteral("simple"));
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.connected(); }));
        controller.stopPolling();

        QQuickWindow window;
        QQmlEngine engine;
        auto *page = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nEnvironmentsPage {}", {{QStringLiteral("manager"), QVariant::fromValue(&controller)}}));
        QVERIFY(page);
        host(window, page);
        QTest::qWait(100);

        auto *open = allItems(page, QStringLiteral("createEnvironment")).value(0);
        QVERIFY(open);
        QVERIFY(open->isVisible() && open->isEnabled());
        QCOMPARE(open->property("text").toString(), QStringLiteral("+ New environment"));
        // Before it is opened, the flow does not exist and the host is not probed.
        QVERIFY(allItems(page, QStringLiteral("planCreatePage")).isEmpty());
        QVERIFY(!daemon.requests.join('\n').contains(QStringLiteral("host-capabilities")));

        QVERIFY(QMetaObject::invokeMethod(open, "clicked"));
        const auto item = [&](const QString &name) -> QQuickItem * {
            waitFor([&] { for (QQuickItem *i : allItems(page, name)) if (i->isVisible()) return true; return false; });
            for (QQuickItem *i : allItems(page, name)) if (i->isVisible()) return i;
            return nullptr;
        };
        QVERIFY(item(QStringLiteral("planCreatePage")));
        QVERIFY(item(QStringLiteral("familyChooser")));
        QVERIFY(waitFor([&] { auto *q = item(QStringLiteral("questionText")); return q && q->property("text").toString() == QStringLiteral("What are you trying to run or install?"); }));
        auto *wizard = item(QStringLiteral("planCreatePage"));
        const QVariantMap incompatible{{"workload", "operating-system"}, {"display", "app-window"}, {"trust", "untrusted"},
                                       {"os", "linux"}, {"files", "none"}, {"network", "internet"}, {"devices", QVariantList{}}};
        wizard->setProperty("answers", incompatible);
        QVERIFY(item("conflictText"));
        QVERIFY(item("blockerReason_display")->property("text").toString().contains("individual app windows"));
        QVERIFY(item("osProviderStatus"));
        QVERIFY(waitFor([&] { return item("osProviderStatus")->property("text").toString().contains("libvirt (session)"); }));
        wizard->setProperty("answers", QVariantMap{});
        // Nothing is reviewed or made before the questions are answered.
        QVERIFY(!item(QStringLiteral("planReview")));

        // Opening only observed: nothing was created, enrolled, started or stopped.
        const QString log = daemon.requests.join('\n');
        for (const QString &verb : {QStringLiteral("integrated-create"), QStringLiteral("vm-define"), QStringLiteral("enroll"), QStringLiteral("compartment-start"), QStringLiteral("compartment-stop")}) {
            QVERIFY2(!log.contains(verb), qPrintable(verb));
        }
        QVERIFY(!controller.creating());

        // One open question at a time: a tool box needs no devices and is Linux, so only files, network and trust are asked.
        const auto choose = [&](const QString &expectedQuestion, const QString &choice) {
            QVERIFY2(waitFor([&] { auto *q = item(QStringLiteral("questionText")); return q && q->property("text").toString() == expectedQuestion; }), qPrintable(expectedQuestion));
            QQuickItem *button = item(QStringLiteral("choice_") + choice);
            QVERIFY2(button, qPrintable(choice));
            QVERIFY(QMetaObject::invokeMethod(button, "clicked"));
        };
        choose(QStringLiteral("What are you trying to run or install?"), QStringLiteral("cli-toolbox"));
        choose(QStringLiteral("Which of your folders must it reach?"), QStringLiteral("none"));
        choose(QStringLiteral("Does it need the network?"), QStringLiteral("internet"));
        choose(QStringLiteral("Do you trust what it runs?"), QStringLiteral("trusted"));

        // The review: a contained environment (Podman), Medium by default, the catalog's default base, and a name to give.
        QVERIFY(item(QStringLiteral("planReview")));
        QVERIFY(waitFor([&] { return item(QStringLiteral("planSummary"))->property("text").toString().startsWith(QStringLiteral("A contained environment")); }));
        QVERIFY(item(QStringLiteral("preset_medium"))->property("checked").toBool());
        QVERIFY(!item(QStringLiteral("providerBox")));
        QCOMPARE(item(QStringLiteral("planImage"))->property("text").toString(), QString());
        item(QStringLiteral("planImage"))->setProperty("text", QStringLiteral("registry.example/tools:latest"));
        QQuickItem *createButton = item(QStringLiteral("planCreate"));
        QVERIFY(!createButton->isEnabled());
        item(QStringLiteral("planName"))->setProperty("text", QStringLiteral("tools"));
        QVERIFY(waitFor([&] { return createButton->isEnabled(); }));
        QVERIFY(!controller.creating());
        QVERIFY(!daemon.requests.join('\n').contains(QStringLiteral("integrated-create")));

        // An answer can be changed from its chip. Untrusted needs a separate computer, which no provider here offers for a tool
        // box, so the flow says so and offers what would work instead of picking anything weaker.
        QVERIFY(QMetaObject::invokeMethod(item(QStringLiteral("answered_trust")), "clicked"));
        choose(QStringLiteral("Do you trust what it runs?"), QStringLiteral("untrusted"));
        QVERIFY(item(QStringLiteral("conflictBox")));
        QVERIFY(item(QStringLiteral("conflictText"))->property("text").toString().contains(QStringLiteral("Separate computer")));
        QVERIFY(!item(QStringLiteral("planReview")));
        QVERIFY(QMetaObject::invokeMethod(item(QStringLiteral("resolution_trust_unsure")), "clicked"));
        QVERIFY(waitFor([&] { return item(QStringLiteral("planReview")) && !item(QStringLiteral("conflictBox")); }));

        // Create sends it through the same path as the forms.
        item(QStringLiteral("planName"))->setProperty("text", QStringLiteral("tools"));
        QVERIFY(waitFor([&] { return item(QStringLiteral("planCreate")) && item(QStringLiteral("planCreate"))->isEnabled(); }));
        QVERIFY(QMetaObject::invokeMethod(item(QStringLiteral("planCreate")), "clicked"));
        QVERIFY(waitFor([&] { return controller.creating() || controller.lastResult().contains(QStringLiteral("tools")); }));
        QTRY_VERIFY_WITH_TIMEOUT(!controller.creating(), 20000);
        delete page;
    }

    void directCreationUsesReportedProvidersAndRealLocalImages()
    {
        FakeDaemon daemon;
        daemon.distroboxStatus = QStringLiteral("AVAILABLE");
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.connected(); }));
        controller.stopPolling();
        QTemporaryDir local;
        const QString script = local.path() + QStringLiteral("/images.sh");
        QFile imageFile(script);
        QVERIFY(imageFile.open(QIODevice::WriteOnly));
        imageFile.write("#!/bin/sh\necho '[{\"Names\":[\"localhost/fixture:7\"],\"Size\":734003200},{\"Names\":[\"localhost/build-tools:3\"],\"Size\":3221225472},{\"Names\":[\"localhost/test-runtime:2\"],\"Size\":545259520},{\"Names\":[\"localhost/web-runtime:4\"],\"Size\":188743680},{\"Names\":[\"localhost/desktop-base:1\"],\"Size\":1572864000}]'\n");
        imageFile.close();
        imageFile.setPermissions(QFileDevice::ReadOwner | QFileDevice::WriteOwner | QFileDevice::ExeOwner);
        controller.setImageCommand(script);
        QQmlEngine engine;
        QQuickWindow window;
        auto *frame = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nManagerWindow { startCreate: true }", {{QStringLiteral("manager"), QVariant::fromValue(&controller)}}));
        QVERIFY(frame);
        window.resize(1280, 800);
        frame->setParentItem(window.contentItem()); frame->setSize(QSizeF(1280, 800)); window.show();
        QVERIFY(QTest::qWaitForWindowExposed(&window));
        const auto one = [&](const QString &name) -> QQuickItem * { return allItems(frame, name).value(0); };
        QVERIFY(waitFor([&] { return one("directSetupSwitch") && one("directSetupSwitch")->isVisible(); }));
        QVERIFY(QMetaObject::invokeMethod(one("directSetupSwitch"), "clicked"));
        QVERIFY(waitFor([&] { return one("directProvider") && one("directProvider")->property("count").toInt() >= 2; }));
        QVERIFY(!one("questionText")->isVisible());
        auto *page = one("planCreatePage");
        QVERIFY(page);
        const auto chooseProvider = [&](const QString &provider) {
            for (auto *row : allItems(frame, QStringLiteral("directProviderRow"))) {
                if (row->property("providerId").toString() == provider) {
                    QTest::mouseClick(&window, Qt::LeftButton, Qt::NoModifier, row->mapToScene(row->boundingRect().center()).toPoint());
                    return true;
                }
            }
            return false;
        };
        QVERIFY(chooseProvider("distrobox"));
        QVERIFY(waitFor([&] { return page->property("plan").toMap().value("status").toString() == QStringLiteral("ready"); }));
        QCOMPARE(page->property("plan").toMap().value("create").toString(), QStringLiteral("distrobox-create"));
        QVERIFY(one("planImage")->isVisible());
        QVERIFY(one("acceptDistroboxImage")->isVisible());
        QVERIFY(!one("acceptDistroboxImage")->property("checked").toBool());
        one("planImage")->setProperty("text", "localhost/first:1");
        one("acceptDistroboxImage")->setProperty("checked", true);
        one("planImage")->setProperty("text", "");
        QVERIFY(!one("acceptDistroboxImage")->property("checked").toBool());
        QCOMPARE(one("planImage")->property("text").toString(), QString());
        QVERIFY(waitFor([&] { return controller.localImages().size() == 5; }));
        one("planName")->setProperty("text", QStringLiteral("fixture-box"));
        QVERIFY(!one("planCreate")->isEnabled());
        QVERIFY(waitFor([&] { return one("planLocalImage") != nullptr; }));
        one("localImageSearch")->setProperty("text", QStringLiteral("fixture:7"));
        QVERIFY(waitFor([&] { return one("planLocalImages")->property("count").toInt() == 1; }));
        QVERIFY(QMetaObject::invokeMethod(one("planLocalImage"), "clicked"));
        one("localImageSearch")->setProperty("text", QString());
        QCOMPARE(one("planImage")->property("text").toString(), QStringLiteral("localhost/fixture:7"));
        QVERIFY(waitFor([&] { return one("planCreate")->isEnabled(); }));
        QVERIFY(QMetaObject::invokeMethod(one("guidedSetup"), "clicked"));
        QVERIFY(QMetaObject::invokeMethod(one("directSetupSwitch"), "clicked"));
        QCOMPARE(one("planImage")->property("text").toString(), QStringLiteral("localhost/fixture:7"));
        QCOMPARE(one("planName")->property("text").toString(), QStringLiteral("fixture-box"));
        const QString output = qEnvironmentVariable("RAINBOW_MANAGER_SCREENSHOT_DIR");
        if (!output.isEmpty()) { QTest::qWait(250); QVERIFY(window.grabWindow().save(QDir(output).filePath("rainbow-create-name-first-wide.png"))); }
        QVERIFY(chooseProvider("podman-user"));
        QVERIFY(waitFor([&] { return page->property("plan").toMap().value("status").toString() == QStringLiteral("ready"); }));
        QCOMPARE(page->property("plan").toMap().value("create").toString(), QStringLiteral("integrated-create"));
        QVERIFY(one("directResources")->isVisible());
        QVERIFY(QMetaObject::invokeMethod(one("directResources"), "clicked"));
        QVERIFY(one("sizeSliders")->isVisible());
        if (!output.isEmpty()) { QTest::qWait(250); QVERIFY(window.grabWindow().save(QDir(output).filePath("rainbow-create-final-resources.png"))); }
        window.resize(540, 760); frame->setSize(QSizeF(540, 760));
        QVERIFY(QMetaObject::invokeMethod(one("directResources"), "clicked"));
        QVERIFY(waitFor([&] { return one("planCreate")->mapToScene(one("planCreate")->boundingRect().bottomRight()).y() < window.height(); }));
        if (!output.isEmpty()) { QTest::qWait(250); QVERIFY(window.grabWindow().save(QDir(output).filePath("rainbow-create-name-first-compact.png"))); }
        // Empty local result must leave a typed image usable, not recreate a synthetic registry catalog.
        QVERIFY(imageFile.open(QIODevice::WriteOnly | QIODevice::Truncate)); imageFile.write("#!/bin/sh\necho '[]'\n"); imageFile.close();
        controller.loadLocalImages(); QVERIFY(waitFor([&] { return controller.localImages().isEmpty(); }));
        one("planImage")->setProperty("text", QStringLiteral("registry.example/custom:9"));
        QVERIFY(one("planCreate")->isEnabled());
        QVERIFY(chooseProvider("libvirt-session"));
        QVERIFY(waitFor([&] { return one("planInstaller")->isVisible() && one("planBrowseIso")->isVisible(); }));
        one("planInstaller")->setProperty("text", QStringLiteral("/tmp/fixture-os.iso"));
        window.resize(1440, 820); frame->setSize(QSizeF(1440, 820));
        if (!output.isEmpty()) { QTest::qWait(250); QVERIFY(window.grabWindow().save(QDir(output).filePath("rainbow-create-final-vm.png"))); }
        QVERIFY(!controller.creating());
        for (const QString &verb : {QStringLiteral("integrated-create"), QStringLiteral("distrobox-create"), QStringLiteral("vm-define")}) QVERIFY(!daemon.requests.join('\n').contains(verb));
        delete frame;
    }

    // Intermediate shows every question with what was worked out; Advanced adds the provider and the sizes, and a hand-picked
    // provider below the trust floor is an error, not a quiet downgrade.
    void intermediateAndAdvancedShowTheirWorkAndKeepTheSameChecks()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setUiMode(QStringLiteral("intermediate"));
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.connected(); }));
        controller.stopPolling();

        QQuickWindow window;
        QQmlEngine engine;
        auto *flow = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nPlanCreatePage {}", {{QStringLiteral("manager"), QVariant::fromValue(&controller)}}));
        QVERIFY(flow);
        host(window, flow);
        const auto item = [&](const QString &name) -> QQuickItem * {
            waitFor([&] { for (QQuickItem *i : allItems(flow, name)) if (i->isVisible()) return true; return false; });
            for (QQuickItem *i : allItems(flow, name)) if (i->isVisible()) return i;
            return nullptr;
        };
        const auto visibleCount = [&](const QString &name) { int n = 0; for (QQuickItem *i : allItems(flow, name)) n += i->isVisible() ? 1 : 0; return n; };

        // Every question shows at once; the worked-out ones say why.
        QVERIFY(waitFor([&] { return visibleCount(QStringLiteral("questionRow_q.trust")) == 1 && visibleCount(QStringLiteral("questionRow_q.workload")) == 1; }));
        QVERIFY(!item(QStringLiteral("questionText")));
        flow->setProperty("answers", QVariantMap{{QStringLiteral("workload"), QStringLiteral("linux-app")}, {QStringLiteral("files"), QStringLiteral("home")},
                                                 {QStringLiteral("network"), QStringLiteral("internet")}, {QStringLiteral("devices"), QStringList{QStringLiteral("sound")}},
                                                 {QStringLiteral("trust"), QStringLiteral("trusted")}});
        QVERIFY(waitFor([&] { return visibleCount(QStringLiteral("inferredReason")) >= 3; }));
        QVERIFY(item(QStringLiteral("planReason"))->property("text").toString().contains(QStringLiteral("Contained")));
        // Sizes: sliders for what Podman enforces, and a plain note for the disk it cannot limit.
        QVERIFY(item(QStringLiteral("slider_cpu")));
        QVERIFY(item(QStringLiteral("slider_memoryMiB")));
        QVERIFY(!item(QStringLiteral("slider_diskGiB")));
        QVERIFY(item(QStringLiteral("notEnforced_diskGiB"))->property("text").toString().contains(QStringLiteral("Not enforced by Podman")));
        // Linked: one size moves the others with it.
        const QVariantMap before = flow->property("plan").toMap().value(QStringLiteral("resources")).toMap();
        QVERIFY(QMetaObject::invokeMethod(flow, "setSize", Q_ARG(QVariant, QStringLiteral("cpu")), Q_ARG(QVariant, before.value(QStringLiteral("cpu")).toInt() * 2)));
        QVERIFY(waitFor([&] { return flow->property("plan").toMap().value(QStringLiteral("resources")).toMap().value(QStringLiteral("memoryMiB")).toInt() > before.value(QStringLiteral("memoryMiB")).toInt(); }));

        // Advanced: the provider by hand. Distrobox for software that is not trusted is refused with the reason.
        controller.setUiMode(QStringLiteral("advanced"));
        QVERIFY(item(QStringLiteral("providerBox")));
        QVERIFY(item(QStringLiteral("fullForm")));
        QVariantMap answers = flow->property("answers").toMap();
        answers.insert(QStringLiteral("trust"), QStringLiteral("unsure"));
        flow->setProperty("answers", answers);
        flow->setProperty("chosenProvider", QStringLiteral("distrobox"));
        QVERIFY(waitFor([&] { return item(QStringLiteral("planError")) != nullptr; }));
        QVERIFY(!item(QStringLiteral("planCreate"))->isEnabled());
        flow->setProperty("chosenProvider", QString());
        QVERIFY(waitFor([&] { return flow->property("plan").toMap().value(QStringLiteral("status")).toString() == QStringLiteral("needs-answers")
                                     || flow->property("plan").toMap().value(QStringLiteral("status")).toString() == QStringLiteral("ready"); }));
        controller.setUiMode(QStringLiteral("simple"));
        delete flow;
    }

    void aContainerWalksTheStepsToAReviewThatSaysWhatItCanReach()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.connected(); }));
        controller.stopPolling();

        // A stand-in for Podman that holds two images, so the list can show what is already here.
        QTemporaryDir podmanDir;
        const QString podman = podmanDir.path() + QStringLiteral("/podman.sh");
        QFile podmanFile(podman);
        QVERIFY(podmanFile.open(QIODevice::WriteOnly));
        podmanFile.write("#!/bin/sh\necho '[{\"Id\":\"a\",\"Names\":[\"localhost/mine:1\",\"quay.io/own/thing:2\"],\"Size\":5}]'\n");
        podmanFile.close();
        podmanFile.setPermissions(QFileDevice::ReadOwner | QFileDevice::WriteOwner | QFileDevice::ExeOwner);
        controller.setImageCommand(podman);

        QQuickWindow window;
        QQmlEngine engine;
        auto *flow = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nCreateEnvironmentPage {}", {{QStringLiteral("manager"), QVariant::fromValue(&controller)}}));
        QVERIFY(flow);
        host(window, flow);
        QTest::qWait(100);
        auto item = [&](const char *name) { return allItems(flow, QString::fromLatin1(name)).value(0); };
        auto click = [&](const char *name) {
            QVERIFY2(waitFor([&] { auto *i = item(name); return i && i->isVisible() && i->isEnabled(); }), name);
            QVERIFY(QMetaObject::invokeMethod(item(name), "clicked"));
            QTest::qWait(30);
        };

        QCOMPARE(flow->property("mode").toString(), QStringLiteral("start"));
        click("startNew");
        QCOMPARE(flow->property("mode").toString(), QStringLiteral("steps"));
        // The kind has to be chosen before the first step can be left, and neither kind is the default.
        QVERIFY(!item("stepNext")->isEnabled());
        QVERIFY(!item("chooseContainer")->property("checked").toBool());
        QVERIFY(!item("chooseVm")->property("checked").toBool());
        click("chooseContainer");
        click("stepNext");
        QCOMPARE(flow->property("stepKey").toString(), QStringLiteral("base"));
        // A step cannot be left empty: the image is needed first.
        QVERIFY(!item("stepNext")->isEnabled());
        QObject *engineObject = qvariant_cast<QObject *>(flow->property("engine"));
        QVERIFY(engineObject);
        // The base step offers a searchable list: images already here first, then suggestions. It narrows as the person
        // types, and choosing one fills the image.
        QVERIFY(allItems(flow, QStringLiteral("imageChoice")).isEmpty());
        QVERIFY(waitFor([&] { return allItems(flow, QStringLiteral("localImageChoice")).size() == 2; }));
        QVERIFY(item("localHeader")->isVisible());
        engineObject->setProperty("imageText", QStringLiteral("mine"));
        QVERIFY(waitFor([&] { return allItems(flow, QStringLiteral("localImageChoice")).size() == 1; }));
        click("localImageChoice");
        QCOMPARE(engineObject->property("imageText").toString(), QStringLiteral("localhost/mine:1"));
        engineObject->setProperty("imageText", QStringLiteral("zzz-nothing"));
        QVERIFY(waitFor([&] { return allItems(flow, QStringLiteral("imageChoice")).isEmpty() && item("noImageMatch")->isVisible(); }));
        QVERIFY(item("stepNext")->isEnabled());
        engineObject->setProperty("imageText", QStringLiteral("registry.example/tools:latest"));
        click("stepNext");
        QCOMPARE(flow->property("stepKey").toString(), QStringLiteral("name"));
        QVERIFY(!item("stepNext")->isEnabled());
        engineObject->setProperty("nameText", QStringLiteral("fresh-box"));
        click("stepNext");
        QCOMPARE(flow->property("stepKey").toString(), QStringLiteral("resources"));
        click("presetLight");
        QCOMPARE(engineObject->property("memoryText").toString(), QStringLiteral("1024"));
        QCOMPARE(engineObject->property("cpusText").toString(), QStringLiteral("1"));
        click("presetNone");
        QCOMPARE(engineObject->property("memoryText").toString(), QString());
        click("stepNext");
        QCOMPARE(flow->property("stepKey").toString(), QStringLiteral("network"));
        click("netNone");
        QCOMPARE(engineObject->property("networkIndex").toInt(), 2);
        click("stepNext");
        QCOMPARE(flow->property("stepKey").toString(), QStringLiteral("storage"));
        click("homeRead");
        QCOMPARE(engineObject->property("homeIndex").toInt(), 1);
        click("stepNext");
        QCOMPARE(flow->property("stepKey").toString(), QStringLiteral("review"));

        // The review says what will be made and what it can reach, and that the reach is not yet verified.
        QVERIFY(waitFor([&] { return !allItems(flow, QStringLiteral("summaryLine")).isEmpty(); }));
        QStringList lines;
        for (QQuickItem *line : allItems(flow, QStringLiteral("summaryLine"))) lines << line->property("text").toString();
        QVERIFY(lines.contains(QStringLiteral("Name: fresh-box")));
        QVERIFY(lines.contains(QStringLiteral("Kind: Container")));
        QVERIFY(lines.contains(QStringLiteral("Network: No network")));
        const QString reach = item("reachLine")->property("text").toString();
        QVERIFY2(reach.contains(QStringLiteral("home folder (read only)")) && reach.contains(QStringLiteral("no network")), qPrintable(reach));
        // The same spec the form always built goes to the daemon.
        const QVariantMap spec = toMap(engineObject->property("spec"));
        QCOMPARE(spec.value(QStringLiteral("name")).toString(), QStringLiteral("fresh-box"));
        QCOMPARE(spec.value(QStringLiteral("image")).toString(), QStringLiteral("registry.example/tools:latest"));
        QCOMPARE(spec.value(QStringLiteral("home")).toString(), QStringLiteral("READ_ONLY"));
        QCOMPARE(spec.value(QStringLiteral("network")).toString(), QStringLiteral("NONE"));
        QVERIFY(item("createNow")->isEnabled());
        QVERIFY(item("customize")->isVisible());
        // Nothing has been made by reaching the review.
        QVERIFY(!controller.creating());
        QVERIFY(!daemon.requests.join('\n').contains(QStringLiteral("integrated-create")));

        // Customize shows the full form, and Back returns to the same review.
        click("customize");
        QCOMPARE(flow->property("mode").toString(), QStringLiteral("custom"));
        QVERIFY(item("customPane")->isVisible());
        click("customBack");
        QCOMPARE(flow->property("stepKey").toString(), QStringLiteral("review"));

        // Creating moves to the build view and, with no agent to run, ends in a failure that says what happened and offers a retry.
        click("createNow");
        QVERIFY(waitFor([&] { return flow->property("mode").toString() == QStringLiteral("progress"); }));
        QVERIFY(item("progressPane")->isVisible());
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QVERIFY(waitFor([&] { auto *t = item("failTitle"); auto *d = item("doneTitle"); return (t && t->isVisible()) || (d && d->isVisible()); }));
        if (item("failTitle")->isVisible()) {
            QVERIFY(item("failTitle")->property("text").toString().contains(QStringLiteral("fresh-box")));
            QVERIFY(item("tryAgain")->isVisible());
            QVERIFY(item("copyDetails")->isVisible());
            click("tryAgain");
            QCOMPARE(flow->property("stepKey").toString(), QStringLiteral("review"));
        }
        delete flow;
    }

    void anIntentRecommendsAKindAndItsDefaults()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.connected(); }));
        controller.stopPolling();
        controller.setImageCommand(QStringLiteral("/bin/false"));

        QQuickWindow window;
        QQmlEngine engine;
        auto *flow = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nCreateEnvironmentPage {}", {{QStringLiteral("manager"), QVariant::fromValue(&controller)}}));
        QVERIFY(flow);
        host(window, flow);
        QTest::qWait(100);
        auto item = [&](const char *name) { return allItems(flow, QString::fromLatin1(name)).value(0); };
        QVERIFY(QMetaObject::invokeMethod(item("startNew"), "clicked"));
        QTest::qWait(30);
        QVERIFY(waitFor([&] { return allItems(flow, QStringLiteral("intent")).size() == 6; }));
        // Nothing is chosen until the person chooses.
        QVERIFY(!item("stepNext")->isEnabled());
        // "A desktop app in a container" recommends a container that shows windows and plays sound.
        QVERIFY(QMetaObject::invokeMethod(allItems(flow, QStringLiteral("intent")).at(1), "clicked"));
        QVERIFY(waitFor([&] { return flow->property("provider").toString() == QStringLiteral("container"); }));
        QObject *engineObject = qvariant_cast<QObject *>(flow->property("engine"));
        QVERIFY(engineObject);
        QVERIFY(waitFor([&] { return engineObject->property("displayChecked").toBool() && engineObject->property("audioChecked").toBool(); }));
        QVERIFY(item("stepNext")->isEnabled());
        // Windows 11 recommends a virtual machine with the Windows guest.
        QVERIFY(QMetaObject::invokeMethod(allItems(flow, QStringLiteral("intent")).at(4), "clicked"));
        QVERIFY(waitFor([&] { return flow->property("provider").toString() == QStringLiteral("vm"); }));
        QObject *vm = qvariant_cast<QObject *>(flow->property("engine"));
        QVERIFY(waitFor([&] { return vm && vm->property("guestIndex").toInt() == 1; }));
        // The kind can still be chosen directly, with no intent.
        QVERIFY(QMetaObject::invokeMethod(item("chooseContainer"), "clicked"));
        QCOMPARE(flow->property("intent").toString(), QString());
        QCOMPARE(flow->property("provider").toString(), QStringLiteral("container"));
        delete flow;
    }

    void theVirtualMachineKindReadsTheHostOnlyWhenItIsChosen()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.connected(); }));
        controller.stopPolling();

        QQuickWindow window;
        QQmlEngine engine;
        auto *flow = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nCreateEnvironmentPage {}", {{QStringLiteral("manager"), QVariant::fromValue(&controller)}}));
        QVERIFY(flow);
        host(window, flow);
        QTest::qWait(100);
        auto item = [&](const char *name) { return allItems(flow, QString::fromLatin1(name)).value(0); };
        auto click = [&](const char *name) {
            QVERIFY2(waitFor([&] { auto *i = item(name); return i && i->isVisible() && i->isEnabled(); }), name);
            QVERIFY(QMetaObject::invokeMethod(item(name), "clicked"));
            QTest::qWait(30);
        };
        click("startNew");
        QVERIFY(!daemon.requests.join('\n').contains(QStringLiteral("host-capabilities")));
        click("chooseContainer");
        QVERIFY(!daemon.requests.join('\n').contains(QStringLiteral("host-capabilities")));
        click("chooseVm");
        QVERIFY(waitFor([&] { return daemon.requests.join('\n').contains(QStringLiteral("host-capabilities")); }));
        click("stepNext");
        QCOMPARE(flow->property("stepKey").toString(), QStringLiteral("base"));
        // A virtual machine can start from a blank disk, so the installer is optional; it offers no image field.
        QVERIFY(item("mediaField")->isVisible());
        QVERIFY(!item("imageField")->isVisible());
        QVERIFY(item("stepNext")->isEnabled());
        click("stepNext");
        QObject *engineObject = qvariant_cast<QObject *>(flow->property("engine"));
        QVERIFY(engineObject);
        engineObject->setProperty("nameText", QStringLiteral("lab"));
        click("stepNext");
        click("presetHeavy");
        QCOMPARE(engineObject->property("cpusText").toString(), QStringLiteral("4"));
        QCOMPARE(engineObject->property("memoryText").toString(), QStringLiteral("8192"));
        QCOMPARE(engineObject->property("diskText").toString(), QStringLiteral("64"));
        // The network step offers only what a virtual machine can do.
        click("stepNext");
        QVERIFY(item("netInternet")->isVisible());
        QVERIFY(!item("netHost")->isVisible());
        QVERIFY(item("netNone")->isVisible());
        delete flow;
    }
    // Tracker #1008 6.1: one window, ten pages in five groups, a status bar whose counts filter the table, and a drawer when narrow.
    void theManagerWindowHasFourPagesTheUiModeAndANarrowLayout()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setUiMode(QStringLiteral("simple"));
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.stopPolling();
        QTemporaryDir localImages;
        const QString imageCommand = localImages.path() + QStringLiteral("/images.sh");
        QFile imagesFile(imageCommand);
        QVERIFY(imagesFile.open(QIODevice::WriteOnly));
        imagesFile.write("#!/bin/sh\necho '[{\"Names\":[\"registry.example/custom:7\"],\"Size\":10485760}]'\n");
        imagesFile.close();
        imagesFile.setPermissions(QFileDevice::ReadOwner | QFileDevice::WriteOwner | QFileDevice::ExeOwner);
        controller.setImageCommand(imageCommand);


        QQuickWindow window;
        QQmlEngine engine;
        auto *frame = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nManagerWindow {}", {{QStringLiteral("manager"), QVariant::fromValue(&controller)}}));
        QVERIFY(frame);
        window.resize(1180, 760);
        frame->setParentItem(window.contentItem());
        frame->setSize(QSizeF(1180, 760));
        window.show();
        QVERIFY(QTest::qWaitForWindowExposed(&window));
        QVERIFY(waitFor([&] { return allItems(frame, QStringLiteral("tableRow")).size() == 3; }));
        // The first item with this name, once there is one; null (and the test fails) when none appears.
        const auto one = [&](const QString &name) -> QQuickItem * {
            waitFor([&] { return !allItems(frame, name).isEmpty(); });
            const auto list = allItems(frame, name);
            return list.isEmpty() ? nullptr : list.first();
        };

        // A top bar with the four pages that work (tracker #1016 section 1), in order, labels beside the icons.
        const auto items = allItems(frame, QStringLiteral("navItem"));
        QCOMPARE(items.size(), 4);
        const QStringList expected{QStringLiteral("environments"), QStringLiteral("templates"), QStringLiteral("activity"), QStringLiteral("settings")};
        for (int i = 0; i < items.size(); ++i) QCOMPARE(items.at(i)->property("pageId").toString(), expected.at(i));
        QCOMPARE(items.at(1)->property("text").toString(), QStringLiteral("Templates and images"));
        QVERIFY(items.at(0)->property("checked").toBool());
        QVERIFY(!items.at(1)->property("checked").toBool());

        // Simple shows name, state and isolation; Intermediate adds kind and provider, and the change is stored.
        QQuickItem *providerHeader = one(QStringLiteral("header_provider"));
        QQuickItem *kindHeader = one(QStringLiteral("header_kind"));
        QVERIFY(providerHeader && kindHeader && one(QStringLiteral("header_isolation")) && one(QStringLiteral("toolbarPause")));
        QVERIFY(!providerHeader->isVisible());
        QVERIFY(!kindHeader->isVisible());
        QVERIFY(one(QStringLiteral("header_isolation"))->isVisible());
        QVERIFY(!one(QStringLiteral("toolbarPause"))->isVisible());

        // The status bar counts what the daemon reported and says the service is connected.
        QStringList counts;
        for (QQuickItem *label : allItems(frame, QStringLiteral("statusCount"))) if (label->isVisible()) counts << label->property("text").toString();
        QCOMPARE(counts, (QStringList{QStringLiteral("2 running"), QStringLiteral("1 stopped")}));
        QVERIFY(one(QStringLiteral("daemonState"))->property("text").toString().contains(QStringLiteral("Connected")));

        // A count narrows the table to that state, says so, and Show All brings every environment back.
        controller.filteredModel()->setStateFilter(QStringLiteral("stopped"));
        QVERIFY(waitFor([&] { return allItems(frame, QStringLiteral("tableRow")).size() == 1; }));
        QVERIFY(one(QStringLiteral("stateFilterBar"))->isVisible());
        QVERIFY(QMetaObject::invokeMethod(one(QStringLiteral("clearStateFilter")), "clicked"));
        QVERIFY(waitFor([&] { return allItems(frame, QStringLiteral("tableRow")).size() == 3; }));

        // Settings: the UI mode, stored for the next window, and the providers below it.
        QVERIFY(QMetaObject::invokeMethod(items.at(3), "clicked"));
        QVERIFY(waitFor([&] { return !allItems(frame, QStringLiteral("uiMode_simple")).isEmpty(); }));
        QVERIFY(items.at(3)->property("checked").toBool());
        QVERIFY(one(QStringLiteral("uiMode_simple"))->property("checked").toBool());
        QVERIFY(one(QStringLiteral("hostReserve"))->property("text").toString().contains(QStringLiteral("2 processor threads")));
        QQuickItem *intermediate = one(QStringLiteral("uiMode_intermediate"));
        QVERIFY(intermediate && one(QStringLiteral("hostReserve")));
        intermediate->setProperty("checked", true);
        QVERIFY(QMetaObject::invokeMethod(intermediate, "toggled"));
        QCOMPARE(controller.uiMode(), QStringLiteral("intermediate"));
        {
            ContainersController another;
            QCOMPARE(another.uiMode(), QStringLiteral("intermediate"));
        }
        // The table rebuilds its headers for the new columns, so look them up again (the old ones may linger until deleted).
        const auto anyShown = [&](const QString &name) {
            for (QQuickItem *item : allItems(frame, name)) if (item->isVisible()) return true;
            return false;
        };
        // (The table is on the Environments page, which is hidden while Settings shows.)
        QVERIFY(QMetaObject::invokeMethod(frame, "showPage", Q_ARG(QVariant, QStringLiteral("environments"))));
        QVERIFY(waitFor([&] { return anyShown(QStringLiteral("header_provider")) && anyShown(QStringLiteral("header_kind")); }));
        QVERIFY(QMetaObject::invokeMethod(frame, "showPage", Q_ARG(QVariant, QStringLiteral("settings"))));
        controller.setUiMode(QStringLiteral("nonsense"));
        QCOMPARE(controller.uiMode(), QStringLiteral("intermediate"));

        // Providers, on their own tab (the earlier Providers page id opens it): the service first, then the service's own
        // report in its alphabetical order, verbatim.
        QVERIFY(QMetaObject::invokeMethod(frame, "showPage", Q_ARG(QVariant, QStringLiteral("providers"))));
        QCOMPARE(frame->property("currentPage").toString(), QStringLiteral("settings"));
        QVERIFY(waitFor([&] { return one(QStringLiteral("settingsTabs")) && one(QStringLiteral("settingsTabs"))->property("currentIndex").toInt() == 1; }));
        QVERIFY(waitFor([&] { return allItems(frame, QStringLiteral("providerRow")).size() == 5; }));
        auto providers = allItems(frame, QStringLiteral("providerRow"));
        QCOMPARE(providers.first()->property("providerId").toString(), QStringLiteral("service"));
        QCOMPARE(providers.at(1)->property("providerId").toString(), QStringLiteral("distrobox"));
        QVERIFY(QMetaObject::invokeMethod(providers.at(1), "clicked"));
        QVERIFY(waitFor([&] { return one(QStringLiteral("providerStatus"))->property("text").toString().contains(QStringLiteral("Not installed")); }));
        bool setup = false;
        for (QQuickItem *line : allItems(frame, QStringLiteral("reportLine"))) setup |= line->property("text").toString().contains(QStringLiteral("sudo dnf install distrobox"));
        QVERIFY(setup);

        // A service without the report: the providers this window knows, with the host probe's answers.
        daemon.providersSupported = false;
        controller.loadProviders();
        QVERIFY(waitFor([&] { return allItems(frame, QStringLiteral("providerRow")).size() == 4; }));
        providers = allItems(frame, QStringLiteral("providerRow"));
        QVERIFY(QMetaObject::invokeMethod(providers.at(2), "clicked"));
        QVERIFY(waitFor([&] { return allItems(frame, QStringLiteral("providerCapability")).size() == 9; }));

        // The earlier window's page ids still open the page that took their place.
        QVERIFY(QMetaObject::invokeMethod(frame, "showPage", Q_ARG(QVariant, QStringLiteral("environments"))));
        frame->setProperty("currentPage", QStringLiteral("providers"));
        QCOMPARE(frame->property("currentPage").toString(), QStringLiteral("settings"));
        frame->setProperty("currentPage", QStringLiteral("backups"));
        QCOMPARE(frame->property("currentPage").toString(), QStringLiteral("environments"));

        // Templates and images: the contract's catalog; Create from this opens Create on that image, with the mode note.
        QVERIFY(QMetaObject::invokeMethod(frame, "showPage", Q_ARG(QVariant, QStringLiteral("templates"))));
        QVERIFY(waitFor([&] { return allItems(frame, QStringLiteral("imageRow")).size() == 1; }));
        QCOMPARE(one(QStringLiteral("imageRow"))->property("imageRef").toString(), QStringLiteral("registry.example/custom:7"));
        QQuickItem *fedoraRow = nullptr;
        for (QQuickItem *row : allItems(frame, QStringLiteral("imageRow")))
            if (row->property("imageRef").toString() == QStringLiteral("registry.example/custom:7")) fedoraRow = row;
        QVERIFY(fedoraRow);
        QVERIFY(QMetaObject::invokeMethod(allItems(fedoraRow, QStringLiteral("createFromImage")).first(), "clicked"));
        QVERIFY(waitFor([&] { return frame->property("currentPage").toString() == QStringLiteral("environments"); }));
        QVERIFY(waitFor([&] { return !allItems(frame, QStringLiteral("planCreatePage")).isEmpty() && !allItems(frame, QStringLiteral("planImage")).isEmpty(); }));
        QCOMPARE(allItems(frame, QStringLiteral("planCreatePage")).first()->property("initialImage").toString(), QStringLiteral("registry.example/custom:7"));
        QCOMPARE(allItems(frame, QStringLiteral("planImage")).first()->property("text").toString(), QStringLiteral("registry.example/custom:7"));
        QQuickItem *note = one(QStringLiteral("modeNote"));
        QVERIFY(note);
        QVERIFY(!note->isVisible()); // direct creation has no redundant UI-mode footer
        QVERIFY(QMetaObject::invokeMethod(frame, "showPage", Q_ARG(QVariant, QStringLiteral("settings"))));
        QCOMPARE(frame->property("currentPage").toString(), QStringLiteral("settings"));

        // Activity lists what was asked from this window, and a row opens that environment.
        controller.perform(QStringLiteral("dev"), QStringLiteral("start"));
        QVERIFY(waitFor([&] { return controller.runningCount() == 3 && !controller.activity().isEmpty(); }));
        QVERIFY(QMetaObject::invokeMethod(frame, "showPage", Q_ARG(QVariant, QStringLiteral("activity"))));
        QVERIFY(waitFor([&] { return !allItems(frame, QStringLiteral("activityRow")).isEmpty(); }));
        QVERIFY(QMetaObject::invokeMethod(one(QStringLiteral("activityRow")), "clicked"));
        QVERIFY(waitFor([&] { return !allItems(frame, QStringLiteral("detailsTitle")).isEmpty(); }));
        QCOMPARE(one(QStringLiteral("detailsTitle"))->property("text").toString(), QStringLiteral("Dev"));

        // Narrow (Lilac, a small window): no status bar, and the bar shows labeled tabs with their full accessible names.
        window.resize(500, 760);
        frame->setSize(QSizeF(500, 760));
        QVERIFY(waitFor([&] { return !one(QStringLiteral("statusBar"))->isVisible(); }));
        QCOMPARE(items.at(2)->property("display").toInt(), 3); // AbstractButton.TextUnderIcon
        QCOMPARE(items.at(1)->property("text").toString(), QStringLiteral("Templates"));
        QCOMPARE(items.at(0)->property("text").toString(), QStringLiteral("Environments"));
        QVERIFY(items.at(2)->isVisible());
        controller.setUiMode(QStringLiteral("simple"));
        delete frame;
    }

    // Tracker #1008 6.2: filter chips, the columns, the pinned This computer row, and several environments selected at once.
    void theEnvironmentsPageFiltersSelectsSeveralAndPinsThisComputer()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setUiMode(QStringLiteral("intermediate")); // shows the provider column
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.stopPolling();

        QQuickWindow window;
        QQmlEngine engine;
        auto *frame = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nManagerWindow {}", {{QStringLiteral("manager"), QVariant::fromValue(&controller)}}));
        QVERIFY(frame);
        window.resize(1180, 760);
        frame->setParentItem(window.contentItem());
        frame->setSize(QSizeF(1180, 760));
        window.show();
        QVERIFY(QTest::qWaitForWindowExposed(&window));
        QVERIFY(waitFor([&] { return allItems(frame, QStringLiteral("tableRow")).size() == 3; }));

        // The columns: isolation and provider in words, from the provider until the service reports evidence.
        QStringList isolation, providers;
        for (QQuickItem *cell : allItems(frame, QStringLiteral("isolationCell"))) isolation << cell->property("text").toString();
        for (QQuickItem *cell : allItems(frame, QStringLiteral("providerCell"))) providers << cell->property("text").toString();
        QVERIFY2(isolation.join(QLatin1Char('|')).contains(QStringLiteral("Separate computer")), qPrintable(isolation.join(QLatin1Char('|'))));
        QVERIFY(isolation.join(QLatin1Char('|')).contains(QStringLiteral("Integrated")));
        QVERIFY(providers.contains(QStringLiteral("Podman (you)")));
        QVERIFY(providers.contains(QStringLiteral("libvirt (session)")));

        // This computer is pinned on top while nothing narrows the list; double click opens Defaults.
        QQuickItem *host = allItems(frame, QStringLiteral("hostRow")).first();
        QVERIFY(host->isVisible());

        // Chips: Running narrows to the two running environments and hides the host row; Templates matches nothing yet.
        QVERIFY(QMetaObject::invokeMethod(allItems(frame, QStringLiteral("chip_running")).first(), "clicked"));
        QVERIFY(waitFor([&] { return allItems(frame, QStringLiteral("tableRow")).size() == 2; }));
        QVERIFY(!host->isVisible());
        auto *typeFilter = allItems(frame, QStringLiteral("kindFilterMenuButton")).first();
        QVERIFY(typeFilter->isVisible());
        QVERIFY(QMetaObject::invokeMethod(typeFilter, "clicked"));
        // Popups live in the window's overlay, not under the page's visual tree.
        QVERIFY(waitFor([&] { return !allItems(window.contentItem(), QStringLiteral("kindFilter_template")).isEmpty(); }));
        auto *templateFilter = allItems(window.contentItem(), QStringLiteral("kindFilter_template")).first();
        QVERIFY(QMetaObject::invokeMethod(templateFilter, "triggered"));
        QTest::keyClick(&window, Qt::Key_Escape);
        QVERIFY(waitFor([&] { return allItems(frame, QStringLiteral("tableRow")).isEmpty(); }));
        QCOMPARE(controller.filteredModel()->stateFilter(), QString());
        QVERIFY(waitFor([&] { return allItems(frame, QStringLiteral("clearFilters")).first()->isVisible(); }));
        QVERIFY(QMetaObject::invokeMethod(allItems(frame, QStringLiteral("clearFilters")).first(), "clicked"));
        QVERIFY(waitFor([&] { return allItems(frame, QStringLiteral("tableRow")).size() == 3 && host->isVisible(); }));

        // Several at once: the toolbar's Start acts on each selected one that can start; single-only actions say why not.
        QQuickItem *table = allItems(frame, QStringLiteral("environmentTable")).first();
        table->setProperty("selectedIds", QStringList{QStringLiteral("web"), QStringLiteral("dev")});
        table->setProperty("selectedId", QStringLiteral("dev"));
        QQuickItem *start = allItems(frame, QStringLiteral("toolbarStart")).first();
        QVERIFY(waitFor([&] { return start->isEnabled(); }));
        QVERIFY(!allItems(frame, QStringLiteral("toolbarDetails")).first()->isEnabled());
        QVERIFY(QMetaObject::invokeMethod(start, "clicked"));
        QVERIFY(waitFor([&] { return controller.runningCount() == 3; }));
        QVERIFY(!daemon.requests.join(QLatin1Char('\n')).contains(QStringLiteral("compartment-start web")));

        QVERIFY(QMetaObject::invokeMethod(host, "doubleClicked"));
        QVERIFY(waitFor([&] { return frame->property("currentPage").toString() == QStringLiteral("settings"); }));
        controller.setUiMode(QStringLiteral("simple"));
        delete frame;
    }

    // The manager uses a real persistent selectable inventory/details surface on a desktop,
    // while the compact window preserves all actions and the explicit full details page.
    void theManagerKeepsSelectedDetailsBesideTheInventory()
    {
        FakeDaemon daemon;
        daemon.addWorkload(daemon.workload("build", "Build runner", "ROOTLESS_PODMAN", QString(64, QLatin1Char('4')), "exited"));
        daemon.addWorkload(daemon.workload("lab", "Lab workstation", "LIBVIRT_QEMU_SESSION", QStringLiteral("adfd7047-bbbb-cccc-dddd-123456789001"), "paused"));
        daemon.addWorkload(daemon.workload("mail", "Mail sandbox", "ROOTLESS_PODMAN", QString(64, QLatin1Char('5')), "running"));
        ContainersController controller;
        controller.setUiMode(QStringLiteral("intermediate"));
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 6; }));
        controller.stopPolling();
        QQmlEngine engine;
        QQuickWindow window;
        auto *frame = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nManagerWindow {}", {{QStringLiteral("manager"), QVariant::fromValue(&controller)}}));
        QVERIFY(frame);
        window.resize(1440, 820);
        frame->setParentItem(window.contentItem());
        frame->setSize(QSizeF(1440, 820));
        window.show();
        QVERIFY(QTest::qWaitForWindowExposed(&window));
        QVERIFY(waitFor([&] { return allItems(frame, QStringLiteral("tableRow")).size() == 6; }));
        const auto one = [&](const QString &name) -> QQuickItem * {
            const auto found = allItems(frame, name);
            return found.isEmpty() ? nullptr : found.first();
        };
        const auto clickRow = [&](const QString &id, Qt::KeyboardModifiers modifiers = Qt::NoModifier) {
            for (auto *row : allItems(frame, QStringLiteral("tableRow"))) {
                if (row->property("workloadId").toString() == id) {
                    QTest::mouseClick(&window, Qt::LeftButton, modifiers, row->mapToScene(row->boundingRect().center()).toPoint());
                    return true;
                }
            }
            return false;
        };
        const auto capture = [&](const QString &name) {
            const QString output = qEnvironmentVariable("RAINBOW_MANAGER_SCREENSHOT_DIR");
            if (output.isEmpty()) return true;
            QTest::qWait(250);
            const QImage picture = window.grabWindow();
            return !picture.isNull() && picture.save(QDir(output).filePath(name));
        };
        QVERIFY(one("inspectorPane") && one("inspectorPane")->isVisible());
        QVERIFY(one("environmentTable")->isVisible());
        QVERIFY(!one("toolbarStart")->isEnabled());
        // The narrow navigator uses concise labels without clipping any choice.
        auto *groupChoice = one("groupChoice");
        QVERIFY(groupChoice);
        const QStringList groupLabels = {QStringLiteral("Group by"), QStringLiteral("Group"),
            QStringLiteral("Kind"), QStringLiteral("Status"), QStringLiteral("Provider"), QStringLiteral("Isolation")};
        for (int i = 0; i < groupLabels.size(); ++i) {
            groupChoice->setProperty("currentIndex", i);
            QCOMPARE(groupChoice->property("displayText").toString(), groupLabels.at(i));
            const QFont font = groupChoice->property("font").value<QFont>();
            QVERIFY(QFontMetricsF(font).horizontalAdvance(groupLabels.at(i)) <= groupChoice->property("availableWidth").toReal());
        }
        groupChoice->setProperty("currentIndex", 0);

        // Real click selects the VM and reveals its actual known status/identity without leaving inventory.
        QVERIFY(clickRow("win"));
        QVERIFY(waitFor([&] { return one("inspectorTitle") && one("inspectorTitle")->property("text").toString() == QStringLiteral("Windows"); }));
        QVERIFY(one("environmentTable")->isVisible());
        QVERIFY(one("environmentNavigator") && one("environmentNavigator")->isVisible());
        QVERIFY(one("workspaceHeader") && one("workspaceHeader")->isVisible());
        QVERIFY(one("identityGroup") && one("identityGroup")->isVisible());
        QVERIFY(one("isolationGroup") && one("isolationGroup")->isVisible());
        QVERIFY(!one("toolbarStart")->isVisible());
        QVERIFY(one("toolbarConsole")->isEnabled());
        QVERIFY(!one("toolbarTerminal")->isEnabled());
        QVERIFY(capture("rainbow-wide-current.png"));
        QVERIFY(QMetaObject::invokeMethod(one("toolbarDetails"), "clicked"));
        QVERIFY(one("environmentTable")->isVisible());
        QVERIFY(QMetaObject::invokeMethod(one("expandInspector"), "clicked"));
        QVERIFY(waitFor([&] { return one("detailsTitle") && one("detailsTitle")->property("text").toString() == QStringLiteral("Windows"); }));
        QVERIFY(one("overviewCards")->isVisible());
        const auto visibleOne = [&](const QString &name) -> QQuickItem * {
            for (auto *item : allItems(frame, name)) if (item->isVisible()) return item;
            return nullptr;
        };
        QVERIFY(waitFor([&] { return visibleOne("vmCpuValue") && visibleOne("vmCpuValue")->property("text").toString() == QStringLiteral("4"); }));
        QVERIFY(waitFor([&] { return visibleOne("vmMemoryValue"); }));
        QCOMPARE(visibleOne("vmMemoryValue")->property("text").toString(), QStringLiteral("8 GiB"));
        // The overview and dedicated CPU/memory tab must lay out distinct rows,
        // including on older Qt 6 releases used by the desktop CI image.
        const auto resourcesDoNotOverlap = [&] {
            auto *cpu = visibleOne("vmCpuValue");
            auto *memory = visibleOne("vmMemoryValue");
            return cpu && memory && cpu->height() > 0 && memory->height() > 0
                && cpu->mapRectToScene(cpu->boundingRect()).bottom()
                    <= memory->mapRectToScene(memory->boundingRect()).top();
        };
        QVERIFY(waitFor(resourcesDoNotOverlap));
        QVERIFY(visibleOne("vmDiskRow"));
        QVERIFY(visibleOne("vmInterfaceRow"));
        QVERIFY(daemon.requests.join('\n').contains(QStringLiteral("compartment-vm-config win")));
        QVERIFY(capture("rainbow-vm-config-wide.png"));
        QVERIFY(one("panel_resources")->isEnabled());
        QVERIFY(QMetaObject::invokeMethod(one("panel_resources"), "clicked"));
        QVERIFY(waitFor(resourcesDoNotOverlap));
        QVERIFY(capture("rainbow-vm-cpu-memory.png"));
        QVERIFY(QMetaObject::invokeMethod(one("panel_storage"), "clicked"));
        QVERIFY(waitFor([&] { return visibleOne("vmDiskRow"); }));
        QVERIFY(capture("rainbow-vm-storage.png"));
        QVERIFY(QMetaObject::invokeMethod(one("networkTab"), "clicked"));
        QVERIFY(waitFor([&] { return visibleOne("vmInterfaceRow"); }));
        QVERIFY(capture("rainbow-vm-network.png"));
        QVERIFY(QMetaObject::invokeMethod(one("overviewTab"), "clicked"));
        // A failed read must remove the previous exact configuration, and retry can restore it.
        daemon.vmConfigUnavailable = true;
        QVERIFY(QMetaObject::invokeMethod(visibleOne("refreshVmConfiguration"), "clicked"));
        QVERIFY(waitFor([&] { return visibleOne("retryVmConfiguration") && !visibleOne("vmCpuValue"); }));
        daemon.vmConfigUnavailable = false;
        QVERIFY(QMetaObject::invokeMethod(visibleOne("retryVmConfiguration"), "clicked"));
        QVERIFY(waitFor([&] { return visibleOne("vmCpuValue") && visibleOne("vmCpuValue")->property("text").toString() == QStringLiteral("4"); }));
        QVERIFY(QMetaObject::invokeMethod(one("generalTab"), "clicked"));
        QVERIFY(capture("rainbow-wide-general.png"));
        QVERIFY(QMetaObject::invokeMethod(one("detailsBack"), "clicked"));
        QVERIFY(waitFor([&] { return !one("detailsTitle"); }));
        QVERIFY(clickRow("web"));
        QVERIFY(waitFor([&] { return one("observedMemory") && one("observedMemory")->isVisible() && one("observedMemory")->property("text").toString() == QStringLiteral("512 MiB RAM in use"); }));
        QVERIFY(capture("rainbow-inventory-final.png"));
        QVERIFY(QMetaObject::invokeMethod(one("expandInspector"), "clicked"));
        QVERIFY(waitFor([&] { return one("observedMemory") && one("observedMemory")->isVisible() && one("observedMemory")->property("text").toString() == QStringLiteral("512 MiB RAM in use"); }));
        QCOMPARE(one("observedMemory")->property("text").toString(), QStringLiteral("512 MiB RAM in use"));
        QCOMPARE(one("observedCpuTime")->property("text").toString(), QStringLiteral("12.5 s total CPU time"));
        QVERIFY(daemon.requests.join('\n').contains(QStringLiteral("compartment-resource-observations web")));
        QVERIFY(capture("rainbow-full-details-final-container.png"));
        QVERIFY(QMetaObject::invokeMethod(one("detailsBack"), "clicked"));
        QVERIFY(waitFor([&] { return !one("detailsTitle"); }));

        // Switching the selection updates exact details and leaves available actions tied to the selected provider.
        QVERIFY(clickRow("dev"));
        QVERIFY(waitFor([&] { return one("inspectorTitle") && one("inspectorTitle")->property("text").toString() == QStringLiteral("Dev"); }));
        QVERIFY(one("toolbarStart")->isEnabled());
        QVERIFY(!one("toolbarConsole")->isEnabled());
        QVERIFY(QMetaObject::invokeMethod(one("toolbarStart"), "clicked"));
        QVERIFY(waitFor([&] { return controller.model()->get("dev").value("workloadState").toString() == QStringLiteral("running"); }));
        QVERIFY(daemon.requests.join(QLatin1Char('\n')).contains(QStringLiteral("compartment-start dev")));
        QVERIFY(!daemon.requests.join(QLatin1Char('\n')).contains(QStringLiteral("compartment-start win")));
        QVERIFY(one("toolbarTerminal")->isEnabled());

        // Compact fallback omits the inspector, but the same selected row and explicit Details action remain useful.
        window.resize(540, 760);
        frame->setSize(QSizeF(540, 760));
        QVERIFY(waitFor([&] { return !one("inspectorPane")->isVisible(); }));
        QVERIFY(one("environmentTable")->isVisible());
        QVERIFY(one("toolbarDetails")->isEnabled());
        QVERIFY(capture("rainbow-compact-header.png"));
        QVERIFY(QMetaObject::invokeMethod(one("toolbarDetails"), "clicked"));
        QVERIFY(waitFor([&] { return one("detailsTitle") && one("detailsTitle")->property("text").toString() == QStringLiteral("Dev"); }));
        QVERIFY(one("detailTerminal")->isVisible());
        QVERIFY(one("detailTerminal")->property("highlighted").toBool());
        QVERIFY(one("detailStop")->isVisible());
        QVERIFY(!one("detailConsole")->isVisible());
        QVERIFY(one("technicalDetailsToggle")->isVisible());
        QVERIFY(!one("modeNote")->isVisible());
        const auto overviewFacts = allItems(frame, QStringLiteral("overviewLine"));
        QVERIFY(!overviewFacts.isEmpty());
        for (auto *fact : overviewFacts) QVERIFY(!fact->isVisible());
        QVERIFY(!one("sharingNote")->isVisible());
        QVERIFY(capture("rainbow-full-details-final-compact.png"));
        QVERIFY(QMetaObject::invokeMethod(one("technicalDetailsToggle"), "clicked"));
        QVERIFY(waitFor([&] { return overviewFacts.first()->isVisible(); }));
        QVERIFY(one("sharingNote")->isVisible());
        QVERIFY(capture("rainbow-compact-overview-technical.png"));
        QVERIFY(QMetaObject::invokeMethod(one("technicalDetailsToggle"), "clicked"));
        QVERIFY(waitFor([&] { return !overviewFacts.first()->isVisible(); }));
        QVERIFY(QMetaObject::invokeMethod(one("detailsBack"), "clicked"));
        QVERIFY(waitFor([&] { return !one("detailsTitle"); }));
        QVERIFY(clickRow("win"));
        QVERIFY(QMetaObject::invokeMethod(one("toolbarDetails"), "clicked"));
        QVERIFY(waitFor([&] { return one("detailsTitle") && one("detailsTitle")->property("text").toString() == QStringLiteral("Windows"); }));
        QVERIFY(waitFor([&] { return visibleOne("vmCpuValue") && visibleOne("vmCpuValue")->property("text").toString() == QStringLiteral("4"); }));
        QVERIFY(capture("rainbow-vm-config-compact.png"));
        controller.setUiMode(QStringLiteral("simple"));
        delete frame;
    }

    // Create lists Distrobox as a third, equal choice only when the service's providers report says it can create boxes.
    void createOffersDistroboxOnlyWhenTheServiceReportsIt()
    {
        for (const bool available : {false, true}) {
            FakeDaemon daemon;
            daemon.distroboxStatus = available ? QStringLiteral("AVAILABLE") : QStringLiteral("NOT_INSTALLED");
            ContainersController controller;
            controller.setSocketPath(daemon.socketPath());
            controller.refresh();
            QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
            controller.stopPolling();
            QQuickWindow window;
            QQmlEngine engine;
            auto *flow = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nCreateEnvironmentPage {}", {{QStringLiteral("manager"), QVariant::fromValue(&controller)}}));
            QVERIFY(flow);
            host(window, flow);
            QVERIFY(waitFor([&] { return controller.providers().value(QStringLiteral("loaded")).toBool(); }));
            QTest::qWait(100);
            const auto buttons = allItems(flow, QStringLiteral("chooseDistrobox"));
            QCOMPARE(buttons.size(), 1);
            QCOMPARE(flow->property("distroboxAvailable").toBool(), available);
            delete flow;
        }
    }

    // Tracker #1008 7.3: the panel popup lists what runs with Open and Shut Down, the rest under Start…, and opens the manager.
    void theTrayPopupListsRunningEnvironmentsAndOpensTheManager()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.stopPolling();
        QTemporaryDir dir;
        const QString out = dir.filePath(QStringLiteral("manager-args"));
        const QString script = dir.filePath(QStringLiteral("manager.sh"));
        {
            QFile file(script);
            QVERIFY(file.open(QIODevice::WriteOnly));
            file.write(QByteArray("#!/bin/sh\necho \"$@\" > ") + out.toUtf8() + "\n");
            file.close();
            file.setPermissions(QFileDevice::ReadOwner | QFileDevice::WriteOwner | QFileDevice::ExeOwner);
        }
        controller.setProperty("managerCommand", script);

        QQuickWindow window;
        QQmlEngine engine;
        auto *tray = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nTrayPopup {}", {{QStringLiteral("controller"), QVariant::fromValue(&controller)}}));
        QVERIFY(tray);
        host(window, tray);
        QVERIFY(waitFor([&] { return allItems(tray, QStringLiteral("trayRow")).size() == 2; }));
        QVERIFY(allItems(tray, QStringLiteral("trayStart")).first()->isEnabled());
        for (QQuickItem *button : allItems(tray, QStringLiteral("trayShutDown"))) QVERIFY(button->isEnabled());

        QVERIFY(QMetaObject::invokeMethod(allItems(tray, QStringLiteral("trayOpenManager")).first(), "clicked"));
        QVERIFY(waitFor([&] { return QFile::exists(out); }));
        // Settings for one environment opens the manager on it; an open window takes the arguments over.
        QFile::remove(out);
        controller.openManager({QStringLiteral("--environment"), QStringLiteral("web")});
        QVERIFY(waitFor([&] { return QFile::exists(out); }));
        QTest::qWait(100);
        QFile file(out);
        QVERIFY(file.open(QIODevice::ReadOnly));
        QCOMPARE(QString::fromUtf8(file.readAll()).trimmed(), QStringLiteral("--environment web"));

        // A shut down from the popup is the same request the window sends.
        QVERIFY(QMetaObject::invokeMethod(allItems(tray, QStringLiteral("trayShutDown")).first(), "clicked"));
        QVERIFY(waitFor([&] { return controller.runningCount() == 1; }));
        QVERIFY(waitFor([&] { return allItems(tray, QStringLiteral("trayRow")).size() == 1; }));
        delete tray;
    }

    // The command line's --environment and --section open that environment on that section once the inventory has it.
    void theManagerWindowOpensTheEnvironmentAndSectionItWasAskedFor()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        QQuickWindow window;
        QQmlEngine engine;
        auto *frame = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nManagerWindow {}",
                                                        {{QStringLiteral("manager"), QVariant::fromValue(&controller)},
                                                         {QStringLiteral("startEnvironment"), QStringLiteral("web")},
                                                         {QStringLiteral("startSection"), QStringLiteral("activity")}}));
        QVERIFY(frame);
        window.resize(1180, 760);
        frame->setParentItem(window.contentItem());
        frame->setSize(QSizeF(1180, 760));
        window.show();
        QVERIFY(QTest::qWaitForWindowExposed(&window));
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.stopPolling();
        QVERIFY(waitFor([&] { return !allItems(frame, QStringLiteral("detailsTitle")).isEmpty()
                                     && allItems(frame, QStringLiteral("detailsTitle")).first()->property("text").toString() == QStringLiteral("Web"); }));
        QVERIFY(allItems(frame, QStringLiteral("activityTab")).first()->property("highlighted").toBool());
        delete frame;
    }
};

QTEST_MAIN(TestViews)
#include "tst_views.moc"
