#include <QJsonObject>
#include "ContainersController.h"
#include "FakeDaemon.h"

#include <QSignalSpy>
#include <QDir>
#include <QFile>
#include <QJsonArray>
#include <QJsonDocument>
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
        qputenv("LAVENDER_TEST_DELETE_REFUSE", (rig.dir.path() + QStringLiteral("/delete-refuse")).toUtf8());
        qputenv("LAVENDER_TEST_DISCOVER", (rig.dir.path() + QStringLiteral("/discover.json")).toUtf8());
        qputenv("LAVENDER_TEST_UNENROLL_FAIL", (rig.dir.path() + QStringLiteral("/unenroll-fail")).toUtf8());
        qputenv("LAVENDER_TEST_DISCOVER_DENY", (rig.dir.path() + QStringLiteral("/discover-deny")).toUtf8());
        qputenv("XDG_STATE_HOME", rig.state.path().toUtf8());
        rig.script = rig.dir.path() + QStringLiteral("/agent.sh");
        QFile file(rig.script);
        file.open(QIODevice::WriteOnly);
        qputenv("LAVENDER_TEST_VMDELETE_REFUSE", (rig.dir.path() + QStringLiteral("/vmdelete-refuse")).toUtf8());
        file.write("#!/bin/sh\n"
                   "echo \"$@\" >> \"$LAVENDER_TEST_LOG\"\n"
                   "case \"$1\" in\n"
                   "discover)\n"
                   "  if [ -f \"$LAVENDER_TEST_DISCOVER_DENY\" ] && [ \"$2\" = \"LIBVIRT_QEMU_SYSTEM\" ]; then echo 'Authorization failed: access denied by polkit' >&2; exit 2; fi\n"
                   "  if [ -f \"$LAVENDER_TEST_DISCOVER\" ]; then cat \"$LAVENDER_TEST_DISCOVER\"; else echo \"{\\\"backend\\\":\\\"${2:-LIBVIRT_QEMU_SESSION}\\\",\\\"workloads\\\":[],\\\"truncated\\\":false}\"; fi ;;\n"
                   "unenroll)\n"
                   "  if [ -f \"$LAVENDER_TEST_UNENROLL_FAIL\" ]; then echo 'No such enrolled workload' >&2; exit 2; fi\n"
                   "  echo '{}' ;;\n"
                   "container-delete)\n"
                   "  if [ -f \"$LAVENDER_TEST_DELETE_REFUSE\" ]; then echo '{\"reasons\":[\"Stop the container first. It is running.\"]}'; exit 2; fi\n"
                   "  echo '{\"compartmentId\":\"web\",\"containerId\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\",\"notes\":[]}' ;;\n"
                   "vm-delete)\n"
                   "  if [ -f \"$LAVENDER_TEST_VMDELETE_REFUSE\" ]; then echo '{\"reasons\":[\"Stop the VM first. It is running.\"]}'; exit 2; fi\n"
                   "  case \"$*\" in\n"
                   "    *--delete-disks*) echo '{\"compartmentId\":\"vm1\",\"uuid\":\"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee\",\"deletedDisks\":[\"/d/vm1.qcow2\"],\"keptDisks\":[\"/elsewhere/other.qcow2\"]}' ;;\n"
                   "    *) echo '{\"compartmentId\":\"vm1\",\"uuid\":\"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee\",\"deletedDisks\":[],\"keptDisks\":[\"/d/vm1.qcow2\"]}' ;;\n"
                   "  esac ;;\n"
                   "vm-define)\n"
                   "  echo '{\"type\":\"defined\",\"uuid\":\"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee\",\"createdDisks\":[\"/d/vm1.qcow2\"]}' ;;\n"
                   "enroll)\n"
                   "  if [ -f \"$LAVENDER_TEST_ENROLL_FAIL\" ]; then echo 'Could not verify the workload: boom' >&2; exit 2; fi\n"
                   "  echo '{\"compartmentId\":\"vm1\",\"instanceId\":\"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee\"}' ;;\n"
                   "esac\n");
        file.close();
        file.setPermissions(QFileDevice::ReadOwner | QFileDevice::WriteOwner | QFileDevice::ExeOwner);
    }

    static QStringList loggedLines(const VmRig &rig)
    {
        QFile file(rig.log);
        return file.open(QIODevice::ReadOnly) ? QString::fromUtf8(file.readAll()).split(QLatin1Char('\n'), Qt::SkipEmptyParts) : QStringList();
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
    void hostStackUsesSelectedFeaturesAndReportsRealMissingTools()
    {
        FakeDaemon daemon;
        daemon.missingStackTools = {QStringLiteral("QEMU_IMG")};
        daemon.distroboxStatus = QStringLiteral("AVAILABLE");
        daemon.imageBased = true;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.loadProviders();
        controller.loadCapabilities();
        QVERIFY(waitFor([&] { return controller.providers().value("loaded").toBool() && controller.capabilities().value("loaded").toBool(); }));
        const auto req = [](const QString &value) { return QVariantMap{{"value", value}}; };
        QVariantMap plan{{"family", "vm"}, {"provider", "libvirt-session"}, {"create", "vm"},
                         {"requirements", QVariantMap{{"os", req("linux")}, {"display", req("full-desktop")}, {"files", req("none")},
                                                       {"network", req("internet")}, {"devices", QVariantMap{{"value", QVariantList{}}}}}}};
        const QVariantMap selected = controller.stackReadiness(plan, "", false, false);
        QCOMPARE(selected.value("blocking").toInt(), 1);
        QCOMPARE(selected.value("command").toString(), QStringLiteral("rpm-ostree install qemu-img"));
        QVERIFY(selected.value("restart").toBool());
        const QVariantMap full = controller.stackReadiness(plan, "", true, false);
        QVERIFY(full.value("rows").toList().size() > selected.value("rows").toList().size());
        QCOMPARE(full.value("blocking").toInt(), 1);
        plan["requirements"] = QVariantMap{{"os", req("windows")}, {"display", req("full-desktop")}, {"files", req("home-read")},
                                            {"network", req("host")}, {"devices", QVariantMap{{"value", QVariantList{}}}}};
        plan["provider"] = "libvirt-system";
        const QVariantMap system = controller.stackReadiness(plan, "", false, true);
        QStringList ids;
        for (const QVariant &row : system.value("rows").toList()) ids << row.toMap().value("id").toString();
        for (const QString &id : {QStringLiteral("SWTPM"), QStringLiteral("VIRTIOFS"), QStringLiteral("VIRTIOFS_TRANSLATE_IDS"),
                                  QStringLiteral("VIRTIOFS_READONLY"), QStringLiteral("QEMU_BRIDGE_HELPER"), QStringLiteral("SEED_ISO")})
            QVERIFY2(ids.contains(id), qPrintable(id));
        const QVariantMap container = controller.stackReadiness(QVariantMap{{"family", "container"}, {"provider", "podman-user"}}, "", false, false);
        QCOMPARE(container.value("blocking").toInt(), 0);
        const QVariantMap box = controller.stackReadiness(QVariantMap{{"family", "container"}, {"provider", "distrobox"},
            {"create", "distrobox-create"}, {"requirements", QVariantMap{{"display", req("app-window")},
             {"devices", QVariantMap{{"value", QVariantList{"sound", "microphone", "camera", "gpu", "usb"}}}}}}}, "", false, false);
        QCOMPARE(box.value("blocking").toInt(), 0); // Inherent Distrobox grants do not require every device to exist.
        const QVariantMap answers{{"workload", "operating-system"}, {"os", "linux"}, {"display", "full-desktop"}, {"files", "none"},
                                  {"network", "internet"}, {"devices", QVariantList{}}, {"persistence", "keep"}, {"trust", "untrusted"}};
        const QString error = controller.createFromPlan(QVariantMap{{"answers", answers}, {"provider", "libvirt-session"}},
                                                        QVariantMap{{"name", "blocked-vm"}});
        QVERIFY(error.contains(QStringLiteral("Host setup")));
        QVERIFY(!daemon.requests.join('\n').contains(QStringLiteral("vm-define")));
    }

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

    void theVerbsGoOverTheDaemonSocketWithoutACommandLineHelper()
    {
        FakeDaemon daemon;
        daemon.verbReplies.insert(QStringLiteral("unenroll"),
                                  QJsonObject{{QStringLiteral("compartmentId"), QStringLiteral("dev")}, {QStringLiteral("instanceId"), QString(64, QLatin1Char('b'))},
                                              {QStringLiteral("restartRequired"), true}});
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.unenroll(QStringLiteral("dev"));
        const QString expected = QStringLiteral("@proto=2 unenroll [\"dev\",\"INTEGRATED_CONTAINER\",\"") + QString(64, QLatin1Char('b')) + QStringLiteral("\"]");
        QVERIFY2(waitFor([&] { return daemon.requests.contains(expected); }), qPrintable(daemon.requests.join(QStringLiteral(" | "))));
        QVERIFY(waitFor([&] { return controller.lastResult().contains(QStringLiteral("Removed Dev from the list")); }));
    }

    void theEnvironmentObjectAndItsCapabilitiesLoadAndChangesGoOneAtATime()
    {
        FakeDaemon daemon;
        daemon.verbReplies.insert(QStringLiteral("environment"),
                                  QJsonObject{{QStringLiteral("type"), QStringLiteral("environment")}, {QStringLiteral("id"), QStringLiteral("dev")},
                                              {QStringLiteral("label"), QStringLiteral("blue")}, {QStringLiteral("tags"), QJsonArray{QStringLiteral("work")}}});
        daemon.verbReplies.insert(QStringLiteral("capabilities"),
                                  QJsonObject{{QStringLiteral("type"), QStringLiteral("capabilities")}, {QStringLiteral("id"), QStringLiteral("dev")},
                                              {QStringLiteral("settings"), QJsonObject{{QStringLiteral("label"), QJsonObject{{QStringLiteral("status"), QStringLiteral("available")}}}}}});
        daemon.verbReplies.insert(QStringLiteral("environment-set"), QJsonObject{{QStringLiteral("type"), QStringLiteral("environmentUpdated")}});
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.loadEnvironment(QStringLiteral("dev"));
        QVERIFY(waitFor([&] { return controller.environment().value(QStringLiteral("label")).toString() == QLatin1String("blue")
                                     && controller.environmentCapabilities().value(QStringLiteral("settings")).toMap().contains(QStringLiteral("label")); }));
        const int before = daemon.requests.size();
        controller.setEnvironmentFields(QStringLiteral("dev"), {QVariantList{QStringLiteral("label"), QStringLiteral("green")},
                                                                QVariantList{QStringLiteral("tags"), QStringLiteral("work,home")}});
        QVERIFY(waitFor([&] { return daemon.requests.mid(before).contains(QStringLiteral("@proto=2 environment [\"dev\"]")); }));
        const QStringList sent = daemon.requests.mid(before);
        const int label = sent.indexOf(QStringLiteral("@proto=2 environment-set [\"dev\",\"label\",\"green\"]"));
        const int tags = sent.indexOf(QStringLiteral("@proto=2 environment-set [\"dev\",\"tags\",\"work,home\"]"));
        QVERIFY2(label >= 0 && tags > label, qPrintable(sent.join(QStringLiteral(" | "))));
        QVERIFY(controller.lastResult().contains(QStringLiteral("Changed Dev's tags.")));
    }

    void aChangeTheDaemonRefusesOpensTheManagerOnThatEnvironment()
    {
        QTemporaryDir dir;
        const QString log = dir.path() + QStringLiteral("/manager-args");
        const QString script = dir.path() + QStringLiteral("/manager");
        QFile file(script);
        QVERIFY(file.open(QIODevice::WriteOnly));
        file.write(QStringLiteral("#!/bin/sh\necho \"$@\" > '%1'\n").arg(log).toUtf8());
        file.close();
        file.setPermissions(QFileDevice::ReadOwner | QFileDevice::WriteOwner | QFileDevice::ExeOwner);
        FakeDaemon daemon;
        daemon.framedRefusal = QStringLiteral("PERMISSION_DENIED");
        ContainersController controller;
        controller.setProperty("managerCommand", script);
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.perform(QStringLiteral("dev"), QStringLiteral("start"));
        QVERIFY(waitFor([&] { QFile f(log); return f.open(QIODevice::ReadOnly) && f.readAll().trimmed() == "--environment dev"; }));
        QVERIFY(waitFor([&] { return controller.lastResult().contains(QStringLiteral("Opened the Environment Manager")); }));
        QCOMPARE(controller.runningCount(), 2);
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

    void vmConfigurationRequiresTheSelectedEnrolledInstance()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.loadVmConfiguration(QStringLiteral("web")); // Not a VM: no native request.
        QVERIFY(controller.vmConfiguration().isEmpty());
        controller.loadVmConfiguration(QStringLiteral("win"));
        const bool received = waitFor([&] { return controller.vmConfiguration().contains(QStringLiteral("report")); });
        const QByteArray diagnostic = QJsonDocument(QJsonObject::fromVariantMap(controller.vmConfiguration())).toJson(QJsonDocument::Compact)
            + " requests: " + daemon.requests.join(QStringLiteral(" | ")).toUtf8();
        QVERIFY2(received, diagnostic.constData());
        const QVariantMap report = controller.vmConfiguration().value(QStringLiteral("report")).toMap();
        QCOMPARE(report.value(QStringLiteral("vcpus")).toInt(), 4);
        QCOMPARE(report.value(QStringLiteral("disks")).toList().size(), 2);
        QVERIFY(daemon.requests.contains(QStringLiteral("@proto=2 compartment-vm-config win 11111111-2222-3333-4444-555555555555")));

        daemon.vmConfigInstanceOverride = QStringLiteral("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
        controller.loadVmConfiguration(QStringLiteral("win"));
        QVERIFY(!controller.vmConfiguration().contains(QStringLiteral("report")));
        QVERIFY(waitFor([&] { return controller.vmConfiguration().value(QStringLiteral("unavailable")).toBool(); }));
        daemon.vmConfigInstanceOverride.clear();
        daemon.vmConfigUnavailable = true;
        controller.loadVmConfiguration(QStringLiteral("win"));
        QVERIFY(waitFor([&] { return controller.vmConfiguration().value(QStringLiteral("unavailable")).toBool(); }));
        QVERIFY(!controller.vmConfiguration().contains(QStringLiteral("report")));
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
        // The old panel is dropped as soon as the next is asked for, so it can never sit under another environment.
        QVERIFY(controller.isolation().isEmpty());
        QVERIFY(waitFor([&] { return controller.isolation().value(QStringLiteral("type")).toString() == QStringLiteral("panel"); }));
        QVERIFY(spy.count() >= 2);
        QCOMPARE(controller.isolation().value(QStringLiteral("claims")).toList().size(), 3);
    }

    void localImagesAreReadFromPodmanAndNothingElse()
    {
        QTemporaryDir dir;
        const QString script = dir.path() + QStringLiteral("/podman.sh");
        QFile file(script);
        QVERIFY(file.open(QIODevice::WriteOnly));
        file.write("#!/bin/sh\n[ \"$1\" = images ] && [ \"$2\" = --format ] && [ \"$3\" = json ] || exit 9\n"
                   "echo '[{\"Id\":\"a\",\"Names\":[\"quay.io/toolbx/arch-toolbox:latest\",\"localhost/mine:1\"],\"Size\":123456},{\"Id\":\"b\",\"Names\":null,\"RepoTags\":[\"<none>:<none>\"],\"Size\":1}]'\n");
        file.close();
        file.setPermissions(QFileDevice::ReadOwner | QFileDevice::WriteOwner | QFileDevice::ExeOwner);
        ContainersController controller;
        controller.setImageCommand(script);
        QVERIFY(controller.localImages().isEmpty());
        controller.loadLocalImages();
        QVERIFY(waitFor([&] { return controller.localImages().size() == 2; }));
        QCOMPARE(controller.localImages().at(0).toMap().value(QStringLiteral("reference")).toString(), QStringLiteral("localhost/mine:1"));
        QCOMPARE(controller.localImages().at(1).toMap().value(QStringLiteral("reference")).toString(), QStringLiteral("quay.io/toolbx/arch-toolbox:latest"));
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

    void aRunningContainerOpensAShellAndOthersSayWhyNot()
    {
        FakeDaemon daemon;
        QTemporaryDir dir;
        const QString out = dir.path() + QStringLiteral("/out.txt");
        qputenv("LAVENDER_TEST_OUT", out.toUtf8());
        // A stand-in podman on PATH, and a stand-in terminal that records what it was asked to run.
        const QString bin = dir.path() + QStringLiteral("/bin");
        QVERIFY(QDir().mkpath(bin));
        QFile podman(bin + QStringLiteral("/podman"));
        QVERIFY(podman.open(QIODevice::WriteOnly));
        podman.write("#!/bin/sh\nexit 0\n");
        podman.close();
        podman.setPermissions(QFileDevice::ReadOwner | QFileDevice::WriteOwner | QFileDevice::ExeOwner);
        qputenv("PATH", (bin + QLatin1Char(':') + QString::fromLocal8Bit(qgetenv("PATH"))).toLocal8Bit());
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setTerminalCommand(viewerScript(dir, 0));
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        QVERIFY(controller.model()->get(QStringLiteral("web")).value(QStringLiteral("canTerminal")).toBool());
        QVERIFY(!controller.model()->get(QStringLiteral("dev")).value(QStringLiteral("canTerminal")).toBool());
        QVERIFY(!controller.model()->get(QStringLiteral("win")).value(QStringLiteral("canTerminal")).toBool());
        // An older service without compartment-enter: the window's own podman exec, running containers only.
        daemon.enterSupported = false;
        controller.openTerminal(QStringLiteral("web"));
        QVERIFY(waitFor([&] { return QFile::exists(out); }));
        QTest::qWait(100);
        {
            QFile file(out);
            QVERIFY(file.open(QIODevice::ReadOnly));
            const QString line = QString::fromUtf8(file.readAll()).trimmed();
            QVERIFY2(line.startsWith(bin + QStringLiteral("/podman exec -it -- ")), qPrintable(line));
            QVERIFY(line.contains(QString(64, QLatin1Char('a'))) || line.contains(QStringLiteral(" sh -c ")));
        }
        QVERIFY(!controller.lastResultIsError());
        controller.openTerminal(QStringLiteral("dev"));
        QVERIFY(waitFor([&] { return controller.lastResultIsError() && controller.lastResult().contains(QStringLiteral("not running")); }));
        controller.openTerminal(QStringLiteral("win"));
        QVERIFY(controller.lastResultIsError());
        QVERIFY(controller.lastResult().contains(QStringLiteral("console")));

        // A service with compartment-enter decides the command: Distrobox's own enter, which also starts a stopped box.
        daemon.enterSupported = true;
        QFile::remove(out);
        controller.openTerminal(QStringLiteral("dev"));
        QVERIFY(waitFor([&] { return QFile::exists(out); }));
        QTest::qWait(100);
        {
            QFile file(out);
            QVERIFY(file.open(QIODevice::ReadOnly));
            const QString line = QString::fromUtf8(file.readAll()).trimmed();
            QVERIFY2(line.endsWith(QStringLiteral("distrobox enter --name Dev")), qPrintable(line));
        }
        QVERIFY(daemon.requests.join(QLatin1Char('\n')).contains(QStringLiteral("compartment-enter dev ")));
    }

    void exportedApplicationsAreThoseDistroboxEnterRunsForThisContainer()
    {
        FakeDaemon daemon;
        QTemporaryDir dir;
        auto write = [&](const QString &name, const QByteArray &body) {
            QFile f(dir.path() + QLatin1Char('/') + name);
            QVERIFY(f.open(QIODevice::WriteOnly));
            f.write(body);
        };
        write(QStringLiteral("web-firefox.desktop"), "[Desktop Entry]\nName=Firefox (on Web)\nExec=/usr/bin/distrobox-enter  -n Web --  /usr/bin/firefox %U\n");
        write(QStringLiteral("web-quoted.desktop"), "[Desktop Entry]\nName=Editor\nExec=/usr/bin/distrobox-enter --name \"Web\" -- edit\n");
        write(QStringLiteral("webby.desktop"), "[Desktop Entry]\nName=Other container\nExec=/usr/bin/distrobox-enter -n Webby -- app\n");
        write(QStringLiteral("hidden.desktop"), "[Desktop Entry]\nName=Hidden\nNoDisplay=true\nExec=/usr/bin/distrobox-enter -n Web -- x\n");
        write(QStringLiteral("plain.desktop"), "[Desktop Entry]\nName=Plain\nExec=/usr/bin/gedit\n");
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setApplicationDirs({dir.path()});
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        QStringList names;
        for (const QVariant &app : controller.exportedAppsFor(QStringLiteral("web"))) {
            names << app.toMap().value(QStringLiteral("name")).toString();
        }
        names.sort();
        QCOMPARE(names, (QStringList{QStringLiteral("Editor"), QStringLiteral("Firefox (on Web)")}));
        QVERIFY(controller.exportedAppsFor(QStringLiteral("dev")).isEmpty());
        QVERIFY(controller.exportedAppsFor(QStringLiteral("nothing")).isEmpty());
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
        QVERIFY(waitFor([&] { return controller.lastResult() == QStringLiteral("Paused Web"); }));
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
        QVERIFY2(args.startsWith(QStringLiteral("integrated-create ")) && args.endsWith(QStringLiteral("/rainbow-virtd/specs/box.json box")), qPrintable(args));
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
        QVERIFY2(controller.lastResult() == QStringLiteral("Couldn't stop Web: it did not take effect (it is running)"), qPrintable(controller.lastResult()));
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
        for (const QString &line : loggedLines(rig)) {
            if (line.startsWith(QStringLiteral("enroll "))) {
                QVERIFY2(line.endsWith(QStringLiteral(" LIBVIRT_QEMU_SESSION ") + Uuid() + QStringLiteral(" --require SEPARATE_KERNEL")), qPrintable(line));
            }
        }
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

    void aSystemVmIsCheckedDefinedAndEnrolledOnTheSystemConnectionOnly()
    {
        VmRig rig;
        prepareVmRig(rig);
        qputenv("XDG_RUNTIME_DIR", rig.dir.path().toUtf8());
        FakeDaemon daemon;
        daemon.enroll(QStringLiteral("vm1"), Uuid());
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        controller.createVm(QStringLiteral("vm1"), QStringLiteral("{\"connection\":\"SYSTEM\"}"));
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QCOMPARE(controller.creation().value(QStringLiteral("define")).toString(), QStringLiteral("ok"));
        QCOMPARE(controller.creation().value(QStringLiteral("enroll")).toString(), QStringLiteral("ok"));
        QCOMPARE(controller.creation().value(QStringLiteral("backend")).toString(), QStringLiteral("LIBVIRT_QEMU_SYSTEM"));
        QCOMPARE(callsTo(rig, QStringLiteral("vm-define")), 1);
        QCOMPARE(callsTo(rig, QStringLiteral("enroll")), 1);
        for (const QString &line : loggedLines(rig)) {
            QVERIFY2(!line.contains(QStringLiteral("SESSION")), qPrintable(line));
            if (line.startsWith(QStringLiteral("discover "))) {
                QVERIFY2(line == QStringLiteral("discover LIBVIRT_QEMU_SYSTEM"), qPrintable(line));
            }
            if (line.startsWith(QStringLiteral("enroll "))) {
                QVERIFY2(line.endsWith(QStringLiteral(" LIBVIRT_QEMU_SYSTEM ") + Uuid() + QStringLiteral(" --require SEPARATE_KERNEL")), qPrintable(line));
            }
        }
    }

    void aDeniedSystemConnectionRefusesBeforeDefiningAndNeverFallsBackToTheSession()
    {
        VmRig rig;
        prepareVmRig(rig);
        qputenv("XDG_RUNTIME_DIR", rig.dir.path().toUtf8());
        QFile(rig.dir.path() + QStringLiteral("/discover-deny")).open(QIODevice::WriteOnly);
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        controller.createVm(QStringLiteral("vm1"), QStringLiteral("{\"connection\":\"SYSTEM\"}"));
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QVERIFY(controller.lastResultIsError());
        QVERIFY2(controller.lastResult().contains(QStringLiteral("qemu:///system")), qPrintable(controller.lastResult()));
        QCOMPARE(callsTo(rig, QStringLiteral("vm-define")), 0);
        QCOMPARE(callsTo(rig, QStringLiteral("enroll")), 0);
        for (const QString &line : loggedLines(rig)) {
            QVERIFY2(!line.contains(QStringLiteral("SESSION")), qPrintable(line));
        }
    }

    void anUnknownConnectionIsRefusedAndCreatesNothing()
    {
        VmRig rig;
        prepareVmRig(rig);
        qputenv("XDG_RUNTIME_DIR", rig.dir.path().toUtf8());
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        controller.createVm(QStringLiteral("vm1"), QStringLiteral("{\"connection\":\"ELSEWHERE\"}"));
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QVERIFY(controller.lastResultIsError());
        QCOMPARE(callsTo(rig, QStringLiteral("vm-define")), 0);
        QCOMPARE(callsTo(rig, QStringLiteral("enroll")), 0);
    }

    void aFailedSystemEnrollmentIsRetriedOnTheSystemConnectionAfterReopening()
    {
        VmRig rig;
        prepareVmRig(rig);
        qputenv("XDG_RUNTIME_DIR", rig.dir.path().toUtf8());
        QFile(rig.failFlag).open(QIODevice::WriteOnly);
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        controller.createVm(QStringLiteral("vm1"), QStringLiteral("{\"connection\":\"SYSTEM\"}"));
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QCOMPARE(controller.creation().value(QStringLiteral("enroll")).toString(), QStringLiteral("failed"));
        {
            ContainersController reopened;
            QCOMPARE(reopened.creation().value(QStringLiteral("backend")).toString(), QStringLiteral("LIBVIRT_QEMU_SYSTEM"));
        }
        QFile::remove(rig.failFlag);
        daemon.enroll(QStringLiteral("vm1"), Uuid());
        controller.retryEnrollment();
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QCOMPARE(controller.creation().value(QStringLiteral("enroll")).toString(), QStringLiteral("ok"));
        QCOMPARE(callsTo(rig, QStringLiteral("vm-define")), 1);
        int enrolls = 0;
        for (const QString &line : loggedLines(rig)) {
            if (line.startsWith(QStringLiteral("enroll "))) {
                ++enrolls;
                QVERIFY2(line.contains(QStringLiteral(" LIBVIRT_QEMU_SYSTEM ")) && !line.contains(QStringLiteral("SESSION")), qPrintable(line));
            }
        }
        QCOMPARE(enrolls, 2);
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
    }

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
        QVERIFY(waitFor([&] { return controller.lastResult() == QStringLiteral("Stopped Web"); }));
        QVERIFY(feedbackOf(controller, 0).isEmpty());
    }

    void takingAVmOutOfTheListKeepsItsDisks()
    {
        VmRig rig;
        prepareVmRig(rig);
        FakeDaemon daemon;
        daemon.addWorkload(daemon.workload(QStringLiteral("vm1"), QStringLiteral("Vm1"), QStringLiteral("LIBVIRT_QEMU_SESSION"), Uuid(), QStringLiteral("shutoff")));
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 4; }));
        controller.unenroll(QStringLiteral("vm1"));
        QVERIFY(waitFor([&] { return controller.lastResult().contains(QStringLiteral("Removed Vm1 from the list")); }));
        QVERIFY(!controller.lastResultIsError());
        QVERIFY(controller.lastResult().contains(QStringLiteral("The VM and its disks were not deleted.")));
        QVERIFY(loggedLines(rig).contains(QStringLiteral("unenroll vm1 LIBVIRT_QEMU_SESSION ") + Uuid()));
    }

    void aRemovalTheDaemonDoesNotConfirmIsAFailure()
    {
        VmRig rig;
        prepareVmRig(rig);
        FakeDaemon daemon;
        daemon.addWorkload(daemon.workload(QStringLiteral("vm1"), QStringLiteral("Vm1"), QStringLiteral("LIBVIRT_QEMU_SESSION"), Uuid(), QStringLiteral("shutoff")));
        daemon.enroll(QStringLiteral("vm1"), Uuid()); // the reload still lists it
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 4; }));
        controller.unenroll(QStringLiteral("vm1"));
        QVERIFY(waitFor([&] { return controller.lastResultIsError(); }));
        QVERIFY(controller.lastResult().contains(QStringLiteral("did not confirm")));
        // And a refusal by the agent is reported with its own words.
        QFile(rig.dir.path() + QStringLiteral("/unenroll-fail")).open(QIODevice::WriteOnly);
        controller.unenroll(QStringLiteral("vm1"));
        QVERIFY(waitFor([&] { return controller.lastResult().contains(QStringLiteral("No such enrolled workload")); }));
        QVERIFY(controller.lastResultIsError());
    }

    void forceStopIsBoundToTheRunAndIsNotOfferedForContainers()
    {
        FakeDaemon daemon;
        daemon.vmStopBehavior = QStringLiteral("ignore");
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        QVERIFY(!controller.model()->allows(QStringLiteral("web"), QStringLiteral("force_stop")));
        const int before = daemon.requests.size();
        controller.forceStop(QStringLiteral("web"));
        QVERIFY(controller.lastResultIsError());
        QCOMPARE(daemon.requests.size(), before);
        // A guest that ignores Stop...
        controller.perform(QStringLiteral("win"), QStringLiteral("stop"));
        QVERIFY(waitFor([&] { return controller.lastResult().contains(QStringLiteral("Shutdown requested")); }));
        QVERIFY(controller.model()->allows(QStringLiteral("win"), QStringLiteral("force_stop")));
        // ...is powered off explicitly, for the execution the daemon reports.
        controller.forceStop(QStringLiteral("win"));
        QVERIFY(waitFor([&] { return controller.lastResult() == QStringLiteral("Windows: Stopped"); }));
        QVERIFY(daemon.requests.contains(QStringLiteral("@proto=2 compartment-force-stop win 11111111-2222-3333-4444-555555555555 ") + QString(64, QLatin1Char('e'))));
    }

    void creatingAVmIsRefusedBeforeDefineWhenTheNameOrSpaceIsTaken()
    {
        VmRig rig;
        prepareVmRig(rig);
        qputenv("XDG_RUNTIME_DIR", rig.dir.path().toUtf8());
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        // A VM with this name already exists in libvirt.
        QFile discover(rig.dir.path() + QStringLiteral("/discover.json"));
        QVERIFY(discover.open(QIODevice::WriteOnly));
        discover.write("{\"backend\":\"LIBVIRT_QEMU_SESSION\",\"workloads\":[{\"instanceId\":\"11111111-1111-1111-1111-111111111111\",\"name\":\"vm1\",\"enrolledCompartmentId\":null}],\"truncated\":false}");
        discover.close();
        controller.createVm(QStringLiteral("vm1"), QStringLiteral("{}"));
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QCOMPARE(controller.creation().value(QStringLiteral("define")).toString(), QStringLiteral("refused"));
        QVERIFY(controller.lastResult().contains(QStringLiteral("already exists")));
        QCOMPARE(callsTo(rig, QStringLiteral("vm-define")), 0);
        QFile::remove(discover.fileName());
        // Not enough room for the disk.
        controller.createVm(QStringLiteral("vm1"), QStringLiteral("{\"disks\":[{\"path\":\"") + rig.dir.path() + QStringLiteral("/d.qcow2\",\"createSizeGiB\":900000000}]}"));
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QVERIFY(controller.lastResult().contains(QStringLiteral("not enough free disk space")));
        QCOMPARE(callsTo(rig, QStringLiteral("vm-define")), 0);
    }

    void anExistingListEntryBlocksTheSameNameBeforeDefine()
    {
        VmRig rig;
        prepareVmRig(rig);
        qputenv("XDG_RUNTIME_DIR", rig.dir.path().toUtf8());
        FakeDaemon daemon;
        daemon.addWorkload(daemon.workload(QStringLiteral("vm1"), QStringLiteral("Vm1"), QStringLiteral("LIBVIRT_QEMU_SESSION"), Uuid(), QStringLiteral("shutoff")));
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 4; }));
        QVERIFY(controller.nameTaken(QStringLiteral("vm1")));
        QVERIFY(controller.nameTaken(QStringLiteral("VM1")));
        QVERIFY(!controller.nameTaken(QStringLiteral("other")));
        controller.createVm(QStringLiteral("vm1"), QStringLiteral("{}"));
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QVERIFY(controller.lastResult().contains(QStringLiteral("already in your list")));
        QCOMPARE(callsTo(rig, QStringLiteral("vm-define")), 0);
    }

    void hostEvidenceComesFromTheDaemonsProbes()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        QSignalSpy spy(&controller, &ContainersController::capabilitiesChanged);
        controller.loadCapabilities();
        QVERIFY(waitFor([&] { return spy.count() == 1; }));
        QVariantMap caps = controller.capabilities();
        QVERIFY(caps.value(QStringLiteral("loaded")).toBool());
        QCOMPARE(caps.value(QStringLiteral("host")).toMap().value(QStringLiteral("KVM_DEVICE")).toMap().value(QStringLiteral("status")).toString(), QStringLiteral("AVAILABLE"));
        QCOMPARE(caps.value(QStringLiteral("arches")).toMap().value(QStringLiteral("x86_64")).toMap().value(QStringLiteral("execution")).toString(), QStringLiteral("NATIVE_KVM"));
        QCOMPARE(caps.value(QStringLiteral("arches")).toMap().value(QStringLiteral("aarch64")).toMap().value(QStringLiteral("execution")).toString(), QStringLiteral("EMULATED_TCG"));
        QVERIFY(caps.value(QStringLiteral("bridges")).toStringList().contains(QStringLiteral("virbr0")));
        daemon.kvmAvailable = false;
        controller.loadCapabilities();
        QVERIFY(waitFor([&] { return spy.count() == 2; }));
        caps = controller.capabilities();
        QCOMPARE(caps.value(QStringLiteral("host")).toMap().value(QStringLiteral("KVM_DEVICE")).toMap().value(QStringLiteral("status")).toString(), QStringLiteral("UNAVAILABLE"));
        QCOMPARE(caps.value(QStringLiteral("arches")).toMap().value(QStringLiteral("x86_64")).toMap().value(QStringLiteral("execution")).toString(), QStringLiteral("EMULATED_TCG"));
    }

    // Cameras and USB devices are offered only from what the probe listed, and a choice is judged against the list as it is when
    // Create is pressed: an unplugged, renumbered or never-permitted node is refused and nothing is sent.
    void aCameraOrUsbChoiceIsRefusedWhenTheProbeNoLongerListsIt()
    {
        FakeDaemon daemon;
        daemon.videoNodes = {QStringLiteral("/dev/video0")};
        daemon.usbNodes = {QStringLiteral("/dev/bus/usb/001/002")};
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        QSignalSpy spy(&controller, &ContainersController::capabilitiesChanged);
        controller.loadCapabilities();
        QVERIFY(waitFor([&] { return spy.count() == 1; }));
        const QVariantMap caps = controller.capabilities();
        QCOMPARE(caps.value(QStringLiteral("videoNodes")).toStringList(), QStringList{QStringLiteral("/dev/video0")});
        QCOMPARE(caps.value(QStringLiteral("usbNodes")).toStringList(), QStringList{QStringLiteral("/dev/bus/usb/001/002")});
        QCOMPARE(caps.value(QStringLiteral("host")).toMap().value(QStringLiteral("VIDEO_DEVICE")).toMap().value(QStringLiteral("status")).toString(), QStringLiteral("AVAILABLE"));

        const QString changed = QStringLiteral("The selected device changed");
        const int before = daemon.requests.size();
        QVERIFY(controller.createFromPlan({}, {{QStringLiteral("name"), QStringLiteral("box")}, {QStringLiteral("videoNode"), QStringLiteral("/dev/video7")}}).contains(changed));
        QVERIFY(controller.createFromPlan({}, {{QStringLiteral("name"), QStringLiteral("box")}, {QStringLiteral("usbNode"), QStringLiteral("/dev/bus/usb/001/003")}}).contains(changed));
        // A listed node passes this check (the empty plan is then refused for being incomplete, which is a different reason).
        QVERIFY(!controller.createFromPlan({}, {{QStringLiteral("name"), QStringLiteral("box")}, {QStringLiteral("videoNode"), QStringLiteral("/dev/video0")}}).contains(changed));

        // The camera is unplugged: the next probe lists nothing, so the same choice is now stale.
        daemon.videoNodes.clear();
        controller.loadCapabilities();
        QVERIFY(waitFor([&] { return spy.count() == 2; }));
        QVERIFY(controller.capabilities().value(QStringLiteral("videoNodes")).toStringList().isEmpty());
        QVERIFY(controller.createFromPlan({}, {{QStringLiteral("name"), QStringLiteral("box")}, {QStringLiteral("videoNode"), QStringLiteral("/dev/video0")}}).contains(changed));
        // Nothing was created by any of these.
        for (int i = before; i < daemon.requests.size(); ++i) QVERIFY2(!daemon.requests.at(i).contains(QStringLiteral("create")), qPrintable(daemon.requests.at(i)));
    }

    // A camera's USB route is read from the probe report, kept only for nodes the probe still lists, and carries the reason a
    // non-USB camera cannot go to a VM; the page never invents or edits it.
    void cameraRoutesComeFromTheProbeAndOnlyForListedNodes()
    {
        FakeDaemon daemon;
        daemon.videoNodes = {QStringLiteral("/dev/video0"), QStringLiteral("/dev/video1")};
        daemon.usbNodes = {QStringLiteral("/dev/bus/usb/001/002")};
        daemon.cameras = QJsonArray{
            QJsonObject{{QStringLiteral("videoNode"), QStringLiteral("/dev/video0")}, {QStringLiteral("usbNode"), QStringLiteral("/dev/bus/usb/001/002")},
                        {QStringLiteral("product"), QStringLiteral("Desk Cam")}, {QStringLiteral("alsoCarries"), QJsonArray{QStringLiteral("audio, such as a microphone")}}},
            QJsonObject{{QStringLiteral("videoNode"), QStringLiteral("/dev/video1")}, {QStringLiteral("reason"), QStringLiteral("/dev/video1 is not a USB camera (built-in, PCI or virtual), and a virtual machine can be given a USB device only.")}},
            // A route for a node the probe did not list is dropped, never offered.
            QJsonObject{{QStringLiteral("videoNode"), QStringLiteral("/dev/video9")}, {QStringLiteral("usbNode"), QStringLiteral("/dev/bus/usb/001/002")}}};
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        QSignalSpy spy(&controller, &ContainersController::capabilitiesChanged);
        controller.loadCapabilities();
        QVERIFY(waitFor([&] { return spy.count() == 1; }));
        const QVariantList routes = controller.capabilities().value(QStringLiteral("cameraRoutes")).toList();
        QCOMPARE(routes.size(), 2);
        QCOMPARE(routes.at(0).toMap().value(QStringLiteral("usbNode")).toString(), QStringLiteral("/dev/bus/usb/001/002"));
        QCOMPARE(routes.at(0).toMap().value(QStringLiteral("product")).toString(), QStringLiteral("Desk Cam"));
        QCOMPARE(routes.at(0).toMap().value(QStringLiteral("alsoCarries")).toStringList(), QStringList{QStringLiteral("audio, such as a microphone")});
        QVERIFY(routes.at(1).toMap().value(QStringLiteral("usbNode")).toString().isEmpty());
        QVERIFY(routes.at(1).toMap().value(QStringLiteral("reason")).toString().contains(QStringLiteral("not a USB camera")));
    }

    void deletingAContainerNeedsItsTypedNameAndNeverAppliesToAVm()
    {
        VmRig rig;
        prepareVmRig(rig);
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.deleteContainer(QStringLiteral("web"), QStringLiteral("web")); // wrong case
        QVERIFY(controller.lastResultIsError());
        QVERIFY(controller.lastResult().contains(QStringLiteral("type its name exactly")));
        controller.deleteContainer(QStringLiteral("win"), QStringLiteral("Windows"));
        QVERIFY(controller.lastResultIsError());
        QVERIFY(controller.lastResult().contains(QStringLiteral("disks are kept")));
        QCOMPARE(callsTo(rig, QStringLiteral("container-delete")), 0);
    }

    void aConfirmedDeleteRunsTheAgentAndTheListNoLongerHasTheContainer()
    {
        VmRig rig;
        prepareVmRig(rig);
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.deleteContainer(QStringLiteral("web"), QStringLiteral("Web"));
        QVERIFY(waitFor([&] { return controller.lastResult().contains(QStringLiteral("was deleted")); }));
        QVERIFY(!controller.lastResultIsError());
        QVERIFY(controller.lastResult().contains(QStringLiteral("Folders shared with it were not touched")));
        QVERIFY(loggedLines(rig).contains(QStringLiteral("container-delete web ROOTLESS_PODMAN ") + QString(64, QLatin1Char('a'))));
    }

    void aRefusedDeleteSaysWhyAndKeepsTheContainer()
    {
        VmRig rig;
        prepareVmRig(rig);
        QFile(rig.dir.path() + QStringLiteral("/delete-refuse")).open(QIODevice::WriteOnly);
        FakeDaemon daemon;
        daemon.enroll(QStringLiteral("web"), QString(64, QLatin1Char('a'))); // still listed after the reload
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.deleteContainer(QStringLiteral("web"), QStringLiteral("Web"));
        QVERIFY(waitFor([&] { return controller.lastResultIsError(); }));
        QVERIFY(controller.lastResult().contains(QStringLiteral("was not deleted: Stop the container first.")));
        QCOMPARE(controller.model()->count(), 3);
    }

    void failureTextIsOnePlainClauseAndNeverBackendText()
    {
        const QString generic = QStringLiteral("something went wrong (the details are in the log)");
        QCOMPARE(ContainersController::plainClause(QString()), QString());
        // Words written for a person are shown as they are.
        QCOMPARE(ContainersController::plainClause(QStringLiteral("Could not verify the workload: boom")), QStringLiteral("Could not verify the workload: boom."));
        QCOMPARE(ContainersController::plainClause(QStringLiteral("Stop the container first. It is running.")), QStringLiteral("Stop the container first. It is running."));
        // A trace, a class name, a path, a long ID or a code location is backend text and never reaches the screen.
        QCOMPARE(ContainersController::plainClause(QStringLiteral("Exception in thread \"main\" java.lang.IllegalStateException: Podman could not list\n\tat dev.droidtop.Main.run(Main.kt:42)")), generic);
        QCOMPARE(ContainersController::plainClause(QStringLiteral("java.lang.IllegalStateException: no")), generic);
        QCOMPARE(ContainersController::plainClause(QStringLiteral("cannot open /run/user/1000/podman/podman.sock")), generic);
        QCOMPARE(ContainersController::plainClause(QStringLiteral("no such container ") + QString(64, QLatin1Char('a'))), generic);
        QCOMPARE(ContainersController::plainClause(QStringLiteral("Traceback (most recent call last):\n  File x.py")), generic);
        QCOMPARE(ContainersController::plainClause(QString(500, QLatin1Char('x'))), generic);
    }

    void startAndStopAreAcknowledgedInThePastTenseAndFailuresSayWhatFailedAndWhy()
    {
        FakeDaemon daemon;
        daemon.failingId = QStringLiteral("dev");
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.perform(QStringLiteral("web"), QStringLiteral("pause"));
        QVERIFY(waitFor([&] { return controller.lastResult() == QStringLiteral("Paused Web"); }));
        controller.perform(QStringLiteral("web"), QStringLiteral("resume"));
        QVERIFY(waitFor([&] { return controller.lastResult() == QStringLiteral("Resumed Web"); }));
        controller.perform(QStringLiteral("dev"), QStringLiteral("start"));
        QVERIFY(waitFor([&] { return controller.lastResultIsError(); }));
        QCOMPARE(controller.lastResult(), QStringLiteral("Couldn't start Dev: podman: boom"));
        QVERIFY(!controller.lastResult().endsWith(QLatin1Char('.')) || controller.lastResult().contains(QStringLiteral("boom")));
        // Libvirt's own words are shown, without the lead that repeats what the line already says.
        QCOMPARE(ContainersController::reasonWithoutLead(QStringLiteral("Libvirt could not start the VM: UNIX socket path too long.")), QStringLiteral("UNIX socket path too long."));
        QCOMPARE(ContainersController::reasonWithoutLead(QStringLiteral("Libvirt could not activate the enrolled VM: x")), QStringLiteral("x"));
        QCOMPARE(ContainersController::reasonWithoutLead(QStringLiteral("Unmet guarantee: SEPARATE_KERNEL.")), QStringLiteral("Unmet guarantee: SEPARATE_KERNEL."));
    }

    void aForceStopFailureIsShownWithItsReasonAndASuccessEndsAsStopped()
    {
        FakeDaemon daemon;
        daemon.vmStopBehavior = QStringLiteral("ignore");
        daemon.forceStopFails = QStringLiteral("Libvirt could not force-stop the VM: domain is not running.");
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.forceStop(QStringLiteral("win"));
        QVERIFY(waitFor([&] { return controller.lastResultIsError(); }));
        QCOMPARE(controller.lastResult(), QStringLiteral("Couldn't force stop Windows: domain is not running."));
        QCOMPARE(controller.model()->data(controller.model()->index(2, 0), WorkloadModel::WorkloadStateRole).toString(), QStringLiteral("running"));
        daemon.forceStopFails.clear();
        controller.forceStop(QStringLiteral("win"));
        QVERIFY(waitFor([&] { return controller.lastResult() == QStringLiteral("Windows: Stopped"); }));
    }

    void deletingAVmKeepsItsDisksUnlessTheNameIsTypedForThem()
    {
        VmRig rig;
        prepareVmRig(rig);
        FakeDaemon daemon;
        daemon.addWorkload(daemon.workload(QStringLiteral("vm1"), QStringLiteral("Vm1"), QStringLiteral("LIBVIRT_QEMU_SESSION"), Uuid(), QStringLiteral("shutoff")));
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 4; }));
        // Deleting the disks too needs the exact name; nothing runs without it.
        controller.deleteVm(QStringLiteral("vm1"), true, QStringLiteral("vm1"));
        QVERIFY(controller.lastResultIsError());
        QCOMPARE(callsTo(rig, QStringLiteral("vm-delete")), 0);
        // The default keeps them.
        controller.deleteVm(QStringLiteral("vm1"), false, QString());
        QVERIFY(waitFor([&] { return controller.lastResult().startsWith(QStringLiteral("Deleted Vm1")); }));
        QCOMPARE(controller.lastResult(), QStringLiteral("Deleted Vm1. 1 disk file kept"));
        QVERIFY(loggedLines(rig).contains(QStringLiteral("vm-delete vm1 ") + Uuid()));
        // And with the name typed, disks are deleted and the ones outside the page's folder are reported as kept.
        controller.deleteVm(QStringLiteral("vm1"), true, QStringLiteral("Vm1"));
        QVERIFY(waitFor([&] { return controller.lastResult().contains(QStringLiteral("and 1 disk file")); }));
        QCOMPARE(controller.lastResult(), QStringLiteral("Deleted Vm1 and 1 disk file. 1 disk file kept"));
        QVERIFY(loggedLines(rig).contains(QStringLiteral("vm-delete vm1 ") + Uuid() + QStringLiteral(" --delete-disks")));
        // A container is never deleted through the VM path.
        controller.deleteVm(QStringLiteral("web"), false, QString());
        QVERIFY(controller.lastResult().contains(QStringLiteral("not a virtual machine")));
    }

    void aRefusedVmDeleteSaysWhy()
    {
        VmRig rig;
        prepareVmRig(rig);
        QFile(rig.dir.path() + QStringLiteral("/vmdelete-refuse")).open(QIODevice::WriteOnly);
        FakeDaemon daemon;
        daemon.addWorkload(daemon.workload(QStringLiteral("vm1"), QStringLiteral("Vm1"), QStringLiteral("LIBVIRT_QEMU_SESSION"), Uuid(), QStringLiteral("shutoff")));
        daemon.enroll(QStringLiteral("vm1"), Uuid());
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 4; }));
        controller.deleteVm(QStringLiteral("vm1"), false, QString());
        QVERIFY(waitFor([&] { return controller.lastResultIsError(); }));
        QCOMPARE(controller.lastResult(), QStringLiteral("Couldn't delete Vm1: Stop the VM first. It is running."));
        QCOMPARE(controller.model()->count(), 4);
    }

    void theFolderForANewDiskIsMadeBeforeTheVmIsDefined()
    {
        VmRig rig;
        prepareVmRig(rig);
        qputenv("XDG_RUNTIME_DIR", rig.dir.path().toUtf8());
        FakeDaemon daemon;
        daemon.enroll(QStringLiteral("vm1"), Uuid());
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.setAgentCommand(rig.script);
        const QString folder = rig.dir.path() + QStringLiteral("/data/lavender-containers/disks");
        QVERIFY(!QDir(folder).exists());
        controller.createVm(QStringLiteral("vm1"), QStringLiteral("{\"disks\":[{\"path\":\"") + folder + QStringLiteral("/vm1.qcow2\",\"createSizeGiB\":1}]}"));
        QVERIFY(waitFor([&] { return !controller.creating(); }));
        QVERIFY(QDir(folder).exists());
        QCOMPARE(callsTo(rig, QStringLiteral("vm-define")), 1);
    }

    void aRefreshUpdatesRowsInPlaceAndNeverResetsTheModel()
    {
        FakeDaemon daemon;
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        WorkloadModel *model = controller.model();
        QSignalSpy resets(model, &QAbstractItemModel::modelReset);
        QSignalSpy inserted(model, &QAbstractItemModel::rowsInserted);
        QSignalSpy removed(model, &QAbstractItemModel::rowsRemoved);
        QSignalSpy changed(model, &QAbstractItemModel::dataChanged);
        // Nothing changed: no signal at all, so a view has nothing to redraw.
        controller.refresh();
        QTest::qWait(250);
        QCOMPARE(resets.count() + inserted.count() + removed.count() + changed.count(), 0);
        // One state changed: that row, and no reset.
        daemon.setState(QStringLiteral("dev"), QStringLiteral("running"));
        controller.refresh();
        QVERIFY(waitFor([&] { return changed.count() == 1; }));
        QCOMPARE(changed.first().at(0).toModelIndex().row(), 1);
        QCOMPARE(resets.count(), 0);
        // A workload appears at the end, another leaves the middle: inserted and removed, in order, never a reset.
        daemon.addWorkload(daemon.workload(QStringLiteral("extra"), QStringLiteral("Extra"), QStringLiteral("ROOTLESS_PODMAN"), QString(64, QLatin1Char('c')), QStringLiteral("exited")));
        daemon.removeWorkload(QStringLiteral("dev"));
        controller.refresh();
        QVERIFY(waitFor([&] { return model->count() == 3 && model->workload(QStringLiteral("extra")).contains(QStringLiteral("id")); }));
        QCOMPARE(inserted.count(), 1);
        QCOMPARE(removed.count(), 1);
        QCOMPARE(resets.count(), 0);
        QStringList order;
        for (int row = 0; row < model->count(); ++row) order << model->data(model->index(row, 0), WorkloadModel::WorkloadIdRole).toString();
        QCOMPARE(order, (QStringList{QStringLiteral("web"), QStringLiteral("win"), QStringLiteral("extra")}));
    }

    void aStopTheGuestIgnoresOffersForceStopInsteadOfTellingThePersonToRefresh()
    {
        FakeDaemon daemon;
        daemon.vmStopFails = QStringLiteral("Shutdown was requested, but the VM did not confirm it stopped. Refresh its status.");
        ContainersController controller;
        controller.setSocketPath(daemon.socketPath());
        controller.refresh();
        QVERIFY(waitFor([&] { return controller.model()->count() == 3; }));
        controller.perform(QStringLiteral("win"), QStringLiteral("stop"));
        QVERIFY(waitFor([&] { return controller.lastResultIsError(); }));
        QCOMPARE(controller.lastResult(), QStringLiteral("Couldn't stop Windows. It didn't shut down."));
        QCOMPARE(controller.lastResultAction(), QStringLiteral("forceStop"));
        QCOMPARE(controller.lastResultWorkload(), QStringLiteral("win"));
        // The exact reason stays available, and still says what the daemon said.
        QVERIFY(controller.lastResultDetail().contains(QStringLiteral("did not confirm it stopped")));
        QVERIFY(!controller.lastResult().contains(QStringLiteral("Refresh")));
        // The button asks the same question More > Force stop does.
        QSignalSpy asked(&controller, &ContainersController::forceStopAskedChanged);
        controller.askForceStop();
        QCOMPARE(asked.count(), 1);
        QCOMPARE(controller.forceStopAsked(), QStringLiteral("win"));
        controller.clearForceStopAsked();
        QVERIFY(controller.forceStopAsked().isEmpty());
        // The next result clears the offer.
        controller.perform(QStringLiteral("web"), QStringLiteral("pause"));
        QVERIFY(waitFor([&] { return controller.lastResult() == QStringLiteral("Paused Web"); }));
        QVERIFY(controller.lastResultAction().isEmpty() && controller.lastResultDetail().isEmpty());
        controller.askForceStop();
        QVERIFY(controller.forceStopAsked().isEmpty());
    }

    void instructionsToRefreshAreNeverShownAsAReason()
    {
        QCOMPARE(ContainersController::reasonWithoutLead(QStringLiteral("The enrolled VM is no longer active. Refresh its status.")), QStringLiteral("The enrolled VM is no longer active."));
        QCOMPARE(ContainersController::reasonWithoutLead(QStringLiteral("The selected execution has changed. Refresh the compartment state.")), QStringLiteral("The selected execution has changed."));
        QCOMPARE(ContainersController::reasonWithoutLead(QStringLiteral("Disk is full.")), QStringLiteral("Disk is full."));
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
        QFile staged(runtime.path() + QStringLiteral("/rainbow-virtd/specs/bad.json"));
        QVERIFY(staged.exists());
        QVERIFY(!(staged.permissions() & (QFileDevice::ReadGroup | QFileDevice::ReadOther | QFileDevice::WriteGroup | QFileDevice::WriteOther)));
        QVERIFY(!controller.validateSpec(QStringLiteral("container"), QStringLiteral("../escape"), QStringLiteral("{}")));
        QVERIFY(!controller.validation().value(QStringLiteral("ok")).toBool());
    }
};

QTEST_MAIN(TestController)
#include "tst_controller.moc"
