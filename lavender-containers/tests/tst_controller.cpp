#include "ContainersController.h"
#include "FakeDaemon.h"

#include <QSignalSpy>
#include <QTemporaryDir>
#include <QTest>

class TestController : public QObject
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

private Q_SLOTS:
    void showsTheDaemonsWorkloadsAndOnlyItsActions()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.connected(); }));
        QCOMPARE(controller.model()->count(), 3);
        QCOMPARE(controller.runningCount(), 2);
        QVERIFY(daemon.requests.first().startsWith(QStringLiteral("@proto=2 desktop-snapshot")));
        QVERIFY(controller.model()->allows(QStringLiteral("web"), QStringLiteral("stop")));
        QVERIFY(!controller.model()->allows(QStringLiteral("web"), QStringLiteral("start")));
        QVERIFY(controller.model()->allows(QStringLiteral("dev"), QStringLiteral("start")));
        const QModelIndex vm = controller.model()->index(2, 0);
        QVERIFY(controller.model()->data(vm, WorkloadModel::CanDisplayRole).toBool());
        QCOMPARE(controller.model()->data(vm, WorkloadModel::KindLabelRole).toString(), QStringLiteral("Virtual machine"));
    }

    void startingSendsTheEnrolledInstanceAndShowsTheNewState()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.perform(QStringLiteral("dev"), QStringLiteral("start"));
        QVERIFY(waitFor([&] { return controller.runningCount() == 3; }));
        QVERIFY(daemon.requests.contains(QStringLiteral("@proto=2 compartment-start dev ") + QString(64, QLatin1Char('b'))));
    }

    void refusesAnActionTheLastSnapshotDidNotOffer()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        QSignalSpy spy(&controller, &ContainersController::notification);
        const int before = daemon.requests.size();
        controller.perform(QStringLiteral("web"), QStringLiteral("start"));
        QCOMPARE(spy.count(), 1);
        QVERIFY(spy.first().at(2).toBool());
        QCOMPARE(daemon.requests.size(), before);
    }

    void lifecycleChangesBecomeNotificationsAfterTheFirstSnapshot()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        QSignalSpy spy(&controller, &ContainersController::notification);
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.connected(); }));
        QCOMPARE(spy.count(), 0);
        daemon.setState(QStringLiteral("web"), QStringLiteral("exited"));
        controller.refresh();
        QVERIFY(waitFor([&] { return spy.count() == 1; }));
        QCOMPARE(spy.first().at(0).toString(), QStringLiteral("Web"));
        QVERIFY(spy.first().at(1).toString().contains(QStringLiteral("exited")));
        QVERIFY(!spy.first().at(2).toBool());
        QVERIFY(daemon.requests.last().contains(QStringLiteral("desktop-snapshot 0")));
    }

    void aFailedOperationIsReportedOnceFromTheDaemonsEvent()
    {
        FakeDaemon daemon;
        daemon.failingId = QStringLiteral("web");
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        QSignalSpy spy(&controller, &ContainersController::notification);
        controller.perform(QStringLiteral("web"), QStringLiteral("stop"));
        QVERIFY(waitFor([&] { return spy.count() >= 1; }));
        QTest::qWait(200);
        QCOMPARE(spy.count(), 1);
        QCOMPARE(spy.first().at(1).toString(), QStringLiteral("podman: boom"));
        QVERIFY(spy.first().at(2).toBool());
    }

    void anUnreachableDaemonKeepsTheLastStateAndSaysSo()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.connected(); }));
        daemon.answering = false;
        controller.refresh();
        QVERIFY(waitFor([&] { return !controller.connected(); }));
        QVERIFY(!controller.error().isEmpty());
        QCOMPARE(controller.model()->count(), 3);
        controller.setSocketPath(QStringLiteral("/nonexistent/agent.sock"));
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.error().contains(QStringLiteral("not reachable")); }));
    }

    void isolationIsTheDaemonsPanelUnchanged()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        QSignalSpy spy(&controller, &ContainersController::isolationChanged);
        controller.loadIsolation(QStringLiteral("web"));
        QVERIFY(waitFor([&] { return spy.count() == 1; }));
        QCOMPARE(controller.isolation().value(QStringLiteral("type")).toString(), QStringLiteral("panel"));
        QCOMPARE(controller.isolation().value(QStringLiteral("claims")).toList().size(), 3);
    }

    void specsAreStagedPrivatelyAndValidatedByTheDaemon()
    {
        QTemporaryDir runtime;
        qputenv("XDG_RUNTIME_DIR", runtime.path().toUtf8());
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        QSignalSpy spy(&controller, &ContainersController::validationChanged);
        QVERIFY(controller.validateSpec(QStringLiteral("container"), QStringLiteral("bad"), QStringLiteral("{}")));
        QVERIFY(waitFor([&] { return spy.count() == 1; }));
        QCOMPARE(controller.validation().value(QStringLiteral("ok")).toBool(), false);
        QFile staged(runtime.path() + QStringLiteral("/mytop-container-agent/specs/bad.json"));
        QVERIFY(staged.exists());
        QVERIFY(!(staged.permissions() & (QFileDevice::ReadGroup | QFileDevice::ReadOther | QFileDevice::WriteGroup | QFileDevice::WriteOther)));
        QVERIFY(!controller.validateSpec(QStringLiteral("container"), QStringLiteral("../escape"), QStringLiteral("{}")));
        QVERIFY(!controller.validation().value(QStringLiteral("ok")).toBool());
    }
};

QTEST_MAIN(TestController)
#include "tst_controller.moc"
