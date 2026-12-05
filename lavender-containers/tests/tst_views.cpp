#include "ContainersController.h"
#include "FakeDaemon.h"
#include "Register.h"

#include <QQmlComponent>
#include <QQmlEngine>
#include <QDir>
#include <QFile>
#include <QJSValue>
#include <QTemporaryDir>
#include <QQuickItem>
#include <QQuickWindow>
#include <QSignalSpy>
#include <QTest>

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

private Q_SLOTS:
    void initTestCase()
    {
        LavenderContainers::registerTypes();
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
        QVERIFY2(result.contains(QStringLiteral("done")), qPrintable(result));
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

    void theVmFormBuildsASpecWithItsOwnDiskAndWindowsRequirements()
    {
        ContainersController controller;
        QQuickWindow window;
        QQmlEngine engine;
        auto *form = qobject_cast<QQuickItem *>(create(engine, "import QtQuick\nimport Lavender.Containers 1.0\nCreateVmForm {}", {{QStringLiteral("controller"), QVariant::fromValue(&controller)}}));
        QVERIFY(form);
        host(window, form);
        allItems(form, QStringLiteral("vmNameField")).first()->setProperty("text", QStringLiteral("win"));
        allItems(form, QStringLiteral("guestBox")).first()->setProperty("currentIndex", 1);
        QTest::qWait(50);
        QVERIFY(form->property("valid").toBool());
        const QVariantMap spec = toMap(form->property("spec"));
        QCOMPARE(spec.value(QStringLiteral("guest")).toString(), QStringLiteral("WINDOWS_11"));
        QVERIFY(spec.value(QStringLiteral("tpm")).toBool());
        const QVariantList disks = spec.value(QStringLiteral("disks")).toList();
        QCOMPARE(disks.size(), 1);
        QVERIFY(disks.at(0).toMap().value(QStringLiteral("path")).toString().endsWith(QStringLiteral("/lavender-containers/disks/win.qcow2")));
        QCOMPARE(disks.at(0).toMap().value(QStringLiteral("createSizeGiB")).toInt(), 32);
        QSignalSpy submitted(form, SIGNAL(submitted(QVariant)));
        QVERIFY(QMetaObject::invokeMethod(allItems(form, QStringLiteral("vmCreateButton")).first(), "clicked"));
        QCOMPARE(submitted.count(), 1);
        delete form;
    }

    void aRequestedVmShutdownShowsInTheRowAndNeverAsStopped()
    {
        FakeDaemon daemon;
        daemon.vmStopBehavior = QStringLiteral("ignore");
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
        controller.perform(QStringLiteral("win"), QStringLiteral("stop"));
        QVERIFY(waitFor([&] { return controller.lastResult().contains(QStringLiteral("Shutdown requested")); }));
        QTest::qWait(300);
        QStringList visible;
        for (QQuickItem *label : allItems(view, QStringLiteral("feedbackLabel"))) {
            if (label->isVisible()) visible << label->property("text").toString();
        }
        QCOMPARE(visible, QStringList{QStringLiteral("Shutdown requested")});
        daemon.setState(QStringLiteral("win"), QStringLiteral("shutoff"));
        controller.refresh();
        QTest::qWait(300);
        visible.clear();
        for (QQuickItem *label : allItems(view, QStringLiteral("feedbackLabel"))) {
            if (label->isVisible()) visible << label->property("text").toString();
        }
        QCOMPARE(visible, QStringList{QStringLiteral("Stopped")});
        delete view;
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
        QVERIFY(banner->property("text").toString().startsWith(QStringLiteral("The container service is not running")));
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
        QVERIFY(waitFor([&] { return spy.count() == 1; }));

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
        QVERIFY(waitFor([&] { return spy.count() == 2; }));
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
};

QTEST_MAIN(TestViews)
#include "tst_views.moc"
