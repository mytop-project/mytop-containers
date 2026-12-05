#include "ContainersController.h"
#include "FakeDaemon.h"

#include <QSignalSpy>
#include <QFile>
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

    static const QString Uuid() { return QStringLiteral("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"); }

    struct VmRig {
        QTemporaryDir dir;
        QTemporaryDir state;
        QString log;
        QString failFlag;
        QString script;
    };

    // Stands in for the agent's vm-define and enroll verbs. Records every call; enrollment fails while the flag file exists.
    static void prepareVmRig(VmRig &rig)
    {
        rig.log = rig.dir.path() + QStringLiteral("/log.txt");
        rig.failFlag = rig.dir.path() + QStringLiteral("/fail");
        qputenv("LAVENDER_TEST_LOG", rig.log.toUtf8());
        qputenv("LAVENDER_TEST_ENROLL_FAIL", rig.failFlag.toUtf8());
        qputenv("XDG_STATE_HOME", rig.state.path().toUtf8());
        rig.script = rig.dir.path() + QStringLiteral("/agent.sh");
        QFile file(rig.script);
        file.open(QIODevice::WriteOnly);
        file.write(QByteArray("#!/bin/sh\necho \"$@\" >> \"$LAVENDER_TEST_LOG\"\ncase \"$1\" in\n"
                              "vm-define) echo '{\"type\":\"defined\",\"uuid\":\"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee\",\"createdDisks\":[\"/d/vm1.qcow2\"]}' ;;\n"
                              "enroll) if [ -f \"$LAVENDER_TEST_ENROLL_FAIL\" ]; then echo 'Could not verify the workload: boom' >&2; exit 2; fi\n"
                              "  echo '{\"compartmentId\":\"vm1\",\"instanceId\":\"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee\"}' ;;\nesac\n"));
        file.close();
        file.setPermissions(QFileDevice::ReadOwner | QFileDevice::WriteOwner | QFileDevice::ExeOwner);
    }

    static int callsTo(const VmRig &rig, const QString &verb)
    {
        QFile file(rig.log);
        if (!file.open(QIODevice::ReadOnly)) {
            return 0;
        }
        int count = 0;
        for (const QByteArray &line : file.readAll().split('\n')) {
            count += line.startsWith(verb.toUtf8() + ' ');
        }
        return count;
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
        QVERIFY(waitFor([&] { return controller.serviceDown(); }));
        QVERIFY(controller.error().contains(QStringLiteral("not running")));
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

    // A stand-in for mytop-view-compartment: answers --available, otherwise records its arguments.
    static QString viewerScript(QTemporaryDir &dir, int availableExit)
    {
        const QString path = dir.path() + QStringLiteral("/viewer.sh");
        QFile file(path);
        file.open(QIODevice::WriteOnly);
        file.write(QByteArray("#!/bin/sh\nif [ \"$1\" = \"--available\" ]; then exit ") + QByteArray::number(availableExit)
                   + QByteArray("; fi\necho \"$@\" > \"$LAVENDER_TEST_OUT\"\n"));
        file.close();
        file.setPermissions(QFileDevice::ReadOwner | QFileDevice::WriteOwner | QFileDevice::ExeOwner);
        return path;
    }

    void aVmViewerIsStartedWithTheExecutionTheDaemonReported()
    {
        FakeDaemon daemon;
        QTemporaryDir dir;
        const QString out = dir.path() + QStringLiteral("/out.txt");
        qputenv("LAVENDER_TEST_OUT", out.toUtf8());
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setViewerCommand(viewerScript(dir, 0));
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        const QString expected = QStringLiteral("win 11111111-2222-3333-4444-555555555555 ") + QString(64, QLatin1Char('e'));
        controller.openViewer(QStringLiteral("win"), QStringLiteral("display"));
        QVERIFY(waitFor([&] { return QFile::exists(out); }));
        QTest::qWait(100);
        QFile file(out);
        QVERIFY(file.open(QIODevice::ReadOnly));
        QCOMPARE(QString::fromUtf8(file.readAll()).trimmed(), expected);
        file.close();
        QFile::remove(out);
        controller.openViewer(QStringLiteral("win"), QStringLiteral("console"));
        QVERIFY(waitFor([&] { return QFile::exists(out); }));
        QTest::qWait(100);
        QVERIFY(file.open(QIODevice::ReadOnly));
        QCOMPARE(QString::fromUtf8(file.readAll()).trimmed(), QStringLiteral("--serial ") + expected);
        QVERIFY(!controller.lastResultIsError());
    }

    void aContainerHasNoViewerAndTheReasonIsShown()
    {
        FakeDaemon daemon;
        QTemporaryDir dir;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setViewerCommand(viewerScript(dir, 0));
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.openViewer(QStringLiteral("web"), QStringLiteral("display"));
        QVERIFY(controller.lastResultIsError());
        QVERIFY(controller.lastResult().contains(QStringLiteral("running virtual machine")));
    }

    void aMissingOrBrokenViewerIsReportedNotHidden()
    {
        FakeDaemon daemon;
        QTemporaryDir dir;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        const QByteArray path = qgetenv("PATH");
        qputenv("PATH", "/nonexistent");
        controller.openViewer(QStringLiteral("win"), QStringLiteral("display"));
        qputenv("PATH", path);
        QVERIFY(controller.lastResultIsError());
        QVERIFY(controller.lastResult().contains(QStringLiteral("not installed")));
        controller.setViewerCommand(viewerScript(dir, 1));
        controller.openViewer(QStringLiteral("win"), QStringLiteral("display"));
        QVERIFY(controller.lastResultIsError());
        QVERIFY(controller.lastResult().contains(QStringLiteral("cannot start")));
    }

    void anActionShowsItsProgressAndOutcome()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.perform(QStringLiteral("web"), QStringLiteral("pause"));
        QVERIFY(controller.lastResult().startsWith(QStringLiteral("Pausing")));
        QVERIFY(waitFor([&] { return controller.lastResult().contains(QStringLiteral("done")); }));
        QVERIFY(!controller.lastResultIsError());
        daemon.failingId = QStringLiteral("dev");
        controller.perform(QStringLiteral("dev"), QStringLiteral("start"));
        QVERIFY(waitFor([&] { return controller.lastResultIsError(); }));
        QVERIFY(controller.lastResult().contains(QStringLiteral("podman: boom")));
    }

    static QString agentScript(QTemporaryDir &dir, const QString &outputLine)
    {
        const QString path = dir.path() + QStringLiteral("/agent.sh");
        QFile file(path);
        file.open(QIODevice::WriteOnly);
        file.write(QByteArray("#!/bin/sh\necho \"$@\" > \"$LAVENDER_TEST_OUT\"\necho '") + outputLine.toUtf8() + QByteArray("'\n"));
        file.close();
        file.setPermissions(QFileDevice::ReadOwner | QFileDevice::WriteOwner | QFileDevice::ExeOwner);
        return path;
    }

    void aValidSpecIsCreatedThroughTheAgentAndTheInventoryReloaded()
    {
        QTemporaryDir runtime;
        qputenv("XDG_RUNTIME_DIR", runtime.path().toUtf8());
        QTemporaryDir dir;
        const QString out = dir.path() + QStringLiteral("/out.txt");
        qputenv("LAVENDER_TEST_OUT", out.toUtf8());
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        daemon.enroll(QStringLiteral("box"), QStringLiteral("x"));
        controller.setAgentCommand(agentScript(dir, QStringLiteral("{\"compartmentId\":\"box\",\"containerId\":\"x\",\"shares\":[\"your display\"],\"notes\":[]}")));
        controller.createContainer(QStringLiteral("box"), QStringLiteral("{\"name\":\"box\",\"image\":\"fedora:latest\"}"));
        QVERIFY(controller.creating());
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QVERIFY2(!controller.lastResultIsError(), qPrintable(controller.lastResult()));
        QVERIFY(controller.lastResult().startsWith(QStringLiteral("Created box")));
        QVERIFY(controller.lastResult().contains(QStringLiteral("your display")));
        QVERIFY(daemon.requests.join(QLatin1Char('\n')).contains(QStringLiteral("reload-inventory")));
        QFile file(out);
        QVERIFY(file.open(QIODevice::ReadOnly));
        const QString args = QString::fromUtf8(file.readAll()).trimmed();
        QVERIFY2(args.startsWith(QStringLiteral("integrated-create ")) && args.endsWith(QStringLiteral("/mytop-container-agent/specs/box.json box")), qPrintable(args));
    }

    void aSpecTheDaemonRejectsIsNeverCreated()
    {
        QTemporaryDir runtime;
        qputenv("XDG_RUNTIME_DIR", runtime.path().toUtf8());
        QTemporaryDir dir;
        const QString out = dir.path() + QStringLiteral("/out.txt");
        qputenv("LAVENDER_TEST_OUT", out.toUtf8());
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(agentScript(dir, QStringLiteral("{}")));
        controller.createContainer(QStringLiteral("bad"), QStringLiteral("{}"));
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QVERIFY(controller.lastResultIsError());
        QVERIFY(controller.lastResult().contains(QStringLiteral("Use a plain image reference")));
        QVERIFY(!QFile::exists(out));
    }

    void theAgentsRefusalReasonsAreShown()
    {
        QTemporaryDir runtime;
        qputenv("XDG_RUNTIME_DIR", runtime.path().toUtf8());
        QTemporaryDir dir;
        qputenv("LAVENDER_TEST_OUT", (dir.path() + QStringLiteral("/out.txt")).toUtf8());
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(agentScript(dir, QStringLiteral("{\"reasons\":[\"There is no Wayland socket in this session.\"]}")));
        controller.createContainer(QStringLiteral("box"), QStringLiteral("{}"));
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QVERIFY(controller.lastResultIsError());
        QVERIFY(controller.lastResult().contains(QStringLiteral("There is no Wayland socket")));
    }

    void compartmentIdsFollowTheDaemonsRule()
    {
        QCOMPARE(ContainersController::compartmentIdFor(QStringLiteral("My Dev_Box")), QStringLiteral("my-dev-box"));
        QCOMPARE(ContainersController::compartmentIdFor(QStringLiteral("42box")), QStringLiteral("c-42box"));
        QVERIFY(ContainersController::compartmentIdFor(QString(100, QLatin1Char('a'))).size() <= 64);
    }

    void aPausedWorkloadOffersOnlyResumeSoStopIsNeverRefusedSilently()
    {
        FakeDaemon daemon;
    static QString feedbackOf(ContainersController &controller, int row)
    {
        return controller.model()->data(controller.model()->index(row, 0), WorkloadModel::FeedbackRole).toString();
    }

    static void settle(ContainersController &controller)
    {
        controller.refresh();
        QTest::qWait(150);
    }

    void aVmStopIsOnlyRequestedUntilTheGuestIsObservedShutOff()
    {
        FakeDaemon daemon;
        daemon.vmStopBehavior = QStringLiteral("ignore");
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.perform(QStringLiteral("web"), QStringLiteral("pause"));
        QVERIFY(waitFor([&] { return controller.model()->allows(QStringLiteral("web"), QStringLiteral("resume")); }));
        QVERIFY(!controller.model()->allows(QStringLiteral("web"), QStringLiteral("stop")));
        const int before = daemon.requests.size();
        controller.perform(QStringLiteral("web"), QStringLiteral("stop"));
        QVERIFY(controller.lastResultIsError());
        QCOMPARE(daemon.requests.size(), before);
        // Resume, then stop works.
        controller.perform(QStringLiteral("web"), QStringLiteral("resume"));
        QVERIFY(waitFor([&] { return controller.model()->allows(QStringLiteral("web"), QStringLiteral("stop")); }));
    }

    void aSuccessReplyThatLeavesTheStateUnchangedIsShownAsAFailure()
    {
        FakeDaemon daemon;
        daemon.stuckId = QStringLiteral("web");
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.perform(QStringLiteral("web"), QStringLiteral("stop"));
        QVERIFY(waitFor([&] { return controller.lastResultIsError(); }));
        QVERIFY2(controller.lastResult().contains(QStringLiteral("did not take effect (it is running)")), qPrintable(controller.lastResult()));
    }

    void aVmIsDefinedEnrolledAndListedAsThreeSeparateOutcomes()
    {
        VmRig rig;
        prepareVmRig(rig);
        qputenv("XDG_RUNTIME_DIR", rig.dir.path().toUtf8());
        FakeDaemon daemon;
        daemon.enroll(QStringLiteral("vm1"), Uuid());
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        controller.createVm(QStringLiteral("vm1"), QStringLiteral("{}"));
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        const QVariantMap creation = controller.creation();
        QCOMPARE(creation.value(QStringLiteral("define")).toString(), QStringLiteral("ok"));
        QCOMPARE(creation.value(QStringLiteral("enroll")).toString(), QStringLiteral("ok"));
        QCOMPARE(creation.value(QStringLiteral("inventory")).toString(), QStringLiteral("ok"));
        QCOMPARE(creation.value(QStringLiteral("uuid")).toString(), Uuid());
        QVERIFY(controller.lastResult().contains(Uuid()));
        QVERIFY(!controller.lastResultIsError());
        QCOMPARE(callsTo(rig, QStringLiteral("vm-define")), 1);
        QCOMPARE(callsTo(rig, QStringLiteral("enroll")), 1);
        QVERIFY(!QFile::exists(rig.state.path() + QStringLiteral("/lavender-containers/pending-creation.json")));
    }

    void aFailedEnrollmentKeepsTheUuidAndIsRetriedWithoutDefiningAgain()
    {
        VmRig rig;
        prepareVmRig(rig);
        qputenv("XDG_RUNTIME_DIR", rig.dir.path().toUtf8());
        QFile(rig.failFlag).open(QIODevice::WriteOnly);
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        controller.createVm(QStringLiteral("vm1"), QStringLiteral("{}"));
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QCOMPARE(controller.creation().value(QStringLiteral("define")).toString(), QStringLiteral("ok"));
        QCOMPARE(controller.creation().value(QStringLiteral("enroll")).toString(), QStringLiteral("failed"));
        QCOMPARE(controller.creation().value(QStringLiteral("uuid")).toString(), Uuid());
        QVERIFY(controller.creation().value(QStringLiteral("retryable")).toBool());
        QVERIFY(controller.lastResultIsError());
        QVERIFY(controller.lastResult().contains(Uuid()));
        QVERIFY(controller.lastResult().contains(QStringLiteral("boom")));
        QVERIFY(controller.lastResult().contains(QStringLiteral("disks are untouched")));

        // Reopen Settings: a new controller still knows the VM and offers the retry.
        {
            ContainersController reopened;
            QCOMPARE(reopened.creation().value(QStringLiteral("uuid")).toString(), Uuid());
            QVERIFY(reopened.creation().value(QStringLiteral("retryable")).toBool());
        }
        QFile::remove(rig.failFlag);
        daemon.enroll(QStringLiteral("vm1"), Uuid());
        controller.retryEnrollment();
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QCOMPARE(controller.creation().value(QStringLiteral("enroll")).toString(), QStringLiteral("ok"));
        QCOMPARE(controller.creation().value(QStringLiteral("inventory")).toString(), QStringLiteral("ok"));
        QCOMPARE(callsTo(rig, QStringLiteral("vm-define")), 1);
        QCOMPARE(callsTo(rig, QStringLiteral("enroll")), 2);
        QVERIFY(!QFile::exists(rig.state.path() + QStringLiteral("/lavender-containers/pending-creation.json")));
    }

    void aRejectedReloadIsASeparateFailureAndTheRetryOnlyReloads()
    {
        VmRig rig;
        prepareVmRig(rig);
        qputenv("XDG_RUNTIME_DIR", rig.dir.path().toUtf8());
        FakeDaemon daemon;
        daemon.reloadRejects = QStringLiteral("The inventory is invalid.");
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        controller.createVm(QStringLiteral("vm1"), QStringLiteral("{}"));
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QCOMPARE(controller.creation().value(QStringLiteral("define")).toString(), QStringLiteral("ok"));
        QCOMPARE(controller.creation().value(QStringLiteral("enroll")).toString(), QStringLiteral("ok"));
        QCOMPARE(controller.creation().value(QStringLiteral("inventory")).toString(), QStringLiteral("rejected"));
        QVERIFY(controller.lastResultIsError());
        QVERIFY(controller.lastResult().contains(QStringLiteral("The inventory is invalid.")));
        daemon.reloadRejects.clear();
        daemon.enroll(QStringLiteral("vm1"), Uuid());
        controller.retryEnrollment();
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QCOMPARE(controller.creation().value(QStringLiteral("inventory")).toString(), QStringLiteral("ok"));
        QCOMPARE(callsTo(rig, QStringLiteral("vm-define")), 1);
        QCOMPARE(callsTo(rig, QStringLiteral("enroll")), 1);
    }

    void aReloadThatDoesNotListTheNewVmIsNotASuccess()
    {
        VmRig rig;
        prepareVmRig(rig);
        qputenv("XDG_RUNTIME_DIR", rig.dir.path().toUtf8());
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        controller.createVm(QStringLiteral("vm1"), QStringLiteral("{}"));
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QCOMPARE(controller.creation().value(QStringLiteral("inventory")).toString(), QStringLiteral("missing"));
        QVERIFY(controller.lastResultIsError());
    }

    void aDefinitionTheDaemonRefusesCreatesNothing()
    {
        VmRig rig;
        prepareVmRig(rig);
        qputenv("XDG_RUNTIME_DIR", rig.dir.path().toUtf8());
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        controller.createVm(QStringLiteral("bad"), QStringLiteral("{}"));
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QCOMPARE(controller.creation().value(QStringLiteral("define")).toString(), QStringLiteral("refused"));
        QCOMPARE(callsTo(rig, QStringLiteral("vm-define")), 0);
        QVERIFY(controller.lastResultIsError());
    }

    void theSameVmIdShowsInTheListAfterReopening()
    {
        FakeDaemon daemon;
        daemon.addWorkload(daemon.workload(QStringLiteral("vm1"), QStringLiteral("Vm1"), QStringLiteral("LIBVIRT_QEMU_SESSION"), Uuid(), QStringLiteral("shutoff")));
        for (int round = 0; round < 2; ++round) {
            ContainersController controller;
            controller.setSocketPath(daemon.socketPath());
            controller.refresh();
            QVERIFY(waitFor([&] { return controller.model()->count() == 4; }));
            QCOMPARE(controller.model()->data(controller.model()->index(3, 0), WorkloadModel::InstanceIdRole).toString(), Uuid());
        }
    }

    void aContainerWhoseReloadIsRejectedOrDoesNotListItIsNotReportedCreated()
    {
        for (const QString &mode : {QStringLiteral("rejected"), QStringLiteral("unlisted")}) {
            QTemporaryDir runtime;
            qputenv("XDG_RUNTIME_DIR", runtime.path().toUtf8());
            QTemporaryDir dir;
            qputenv("LAVENDER_TEST_OUT", (dir.path() + QStringLiteral("/out.txt")).toUtf8());
            FakeDaemon daemon;
            if (mode == QLatin1String("rejected")) {
                daemon.reloadRejects = QStringLiteral("stale inventory");
            }
            ContainersController controller;
            controller.setSocketPath(daemon.socketPath());
            controller.setAgentCommand(agentScript(dir, QStringLiteral("{\"compartmentId\":\"box\",\"containerId\":\"x\",\"shares\":[],\"notes\":[]}")));
            controller.createContainer(QStringLiteral("box"), QStringLiteral("{}"));
            QVERIFY(waitFor([&] { return !controller.creating(); }));
            QVERIFY2(controller.lastResultIsError(), qPrintable(mode));
            QVERIFY2(controller.lastResult().contains(QStringLiteral("not managed yet")), qPrintable(controller.lastResult()));
            QVERIFY(!controller.lastResult().startsWith(QStringLiteral("Created")));
        }
        controller.perform(QStringLiteral("win"), QStringLiteral("stop"));
        QVERIFY(waitFor([&] { return controller.lastResult().contains(QStringLiteral("Shutdown requested")); }));
        settle(controller);
        QCOMPARE(controller.lastResult(), QStringLiteral("Windows: Shutdown requested"));
        QCOMPARE(feedbackOf(controller, 2), QStringLiteral("Shutdown requested"));
        QVERIFY(!controller.lastResult().contains(QStringLiteral("done")));
        QVERIFY(!controller.lastResult().contains(QStringLiteral("Stopped")));
        // Observed shutting down.
        daemon.setState(QStringLiteral("win"), QStringLiteral("shutting-down"));
        settle(controller);
        QCOMPARE(controller.lastResult(), QStringLiteral("Windows: Shutting down"));
        QVERIFY(!controller.lastResultIsError());
        // Only an observed shutoff is "Stopped".
        daemon.setState(QStringLiteral("win"), QStringLiteral("shutoff"));
        settle(controller);
        QCOMPARE(controller.lastResult(), QStringLiteral("Windows: Stopped"));
        QCOMPARE(feedbackOf(controller, 2), QStringLiteral("Stopped"));
        QVERIFY(!controller.lastResultIsError());
    }

    void aVmThatPowersOffAtOnceIsStoppedOnlyBecauseItWasObservedSo()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.perform(QStringLiteral("win"), QStringLiteral("stop"));
        QVERIFY(waitFor([&] { return controller.lastResult() == QStringLiteral("Windows: Stopped"); }));
        QCOMPARE(controller.model()->data(controller.model()->index(2, 0), WorkloadModel::WorkloadStateRole).toString(), QStringLiteral("shutoff"));
    }

    void aGuestThatNeverShutsDownIsReportedAsNotConfirmed()
    {
        FakeDaemon daemon;
        daemon.vmStopBehavior = QStringLiteral("ignore");
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setShutdownTimeoutMs(200);
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.perform(QStringLiteral("win"), QStringLiteral("stop"));
        QVERIFY(waitFor([&] { return controller.lastResult().contains(QStringLiteral("Shutdown requested")); }));
        QTest::qWait(300);
        settle(controller);
        QCOMPARE(controller.lastResult(), QStringLiteral("Windows: Shutdown not confirmed"));
        QVERIFY(controller.lastResultIsError());
        QCOMPARE(feedbackOf(controller, 2), QStringLiteral("Shutdown not confirmed"));
    }

    void aVmThatDisappearsIsUnavailableNotStopped()
    {
        FakeDaemon daemon;
        daemon.vmStopBehavior = QStringLiteral("ignore");
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.perform(QStringLiteral("win"), QStringLiteral("stop"));
        QVERIFY(waitFor([&] { return controller.lastResult().contains(QStringLiteral("Shutdown requested")); }));
        daemon.removeWorkload(QStringLiteral("win"));
        settle(controller);
        QCOMPARE(controller.lastResult(), QStringLiteral("Windows: Unavailable"));
        QVERIFY(controller.lastResultIsError());
    }

    void feedbackNeverSurvivesAReplacedInstance()
    {
        FakeDaemon daemon;
        daemon.vmStopBehavior = QStringLiteral("ignore");
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.perform(QStringLiteral("win"), QStringLiteral("stop"));
        QVERIFY(waitFor([&] { return controller.lastResult().contains(QStringLiteral("Shutdown requested")); }));
        settle(controller);
        QCOMPARE(feedbackOf(controller, 2), QStringLiteral("Shutdown requested"));
        daemon.replaceInstance(QStringLiteral("win"), QStringLiteral("99999999-2222-3333-4444-555555555555"));
        settle(controller);
        QCOMPARE(controller.lastResult(), QStringLiteral("Windows: Unavailable"));
        QCOMPARE(feedbackOf(controller, 2), QString());
        // The replacement later powering off must not inherit the old note either.
        daemon.setState(QStringLiteral("win"), QStringLiteral("shutoff"));
        settle(controller);
        QCOMPARE(feedbackOf(controller, 2), QString());
        QVERIFY(controller.lastResult() != QStringLiteral("Windows: Stopped"));
    }

    void aContainerStopKeepsItsImmediateState()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.perform(QStringLiteral("web"), QStringLiteral("stop"));
        QVERIFY(waitFor([&] { return controller.lastResult().contains(QStringLiteral("done (now exited)")); }));
        QVERIFY(feedbackOf(controller, 0).isEmpty());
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
