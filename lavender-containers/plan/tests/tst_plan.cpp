// Runs the contract's resolution vectors against this implementation, and checks the contract itself.
#include "RainbowEnvironmentPlan.h"

#include <QDir>
#include <QFile>
#include <QJsonDocument>
#include <QRegularExpression>
#include <QtTest>

using namespace RainbowPlan;

static QJsonObject readObject(const QString &path)
{
    QFile file(path);
    if (!file.open(QIODevice::ReadOnly)) return {};
    return QJsonDocument::fromJson(file.readAll()).object();
}

static QStringList codes(const QJsonArray &list)
{
    QStringList out;
    for (const QJsonValue &v : list) out.append(v.toObject().value(QStringLiteral("code")).toString());
    return out;
}

static QStringList strings(const QJsonValue &value)
{
    QStringList out;
    for (const QJsonValue &v : value.toArray()) out.append(v.toString());
    return out;
}

static Capabilities capabilitiesFor(const QJsonObject &vector)
{
    QJsonArray providers;
    const QJsonObject statuses = vector.value(QStringLiteral("providers")).toObject();
    for (auto it = statuses.begin(); it != statuses.end(); ++it) {
        QJsonObject record{{QStringLiteral("id"), it.key()}};
        if (it.value().isString()) record.insert(QStringLiteral("status"), it.value().toString());
        else {
            record.insert(QStringLiteral("status"), it.value().toObject().value(QStringLiteral("status")));
            record.insert(QStringLiteral("reason"), it.value().toObject().value(QStringLiteral("reason")));
        }
        providers.append(record);
    }
    QJsonArray evidence;
    for (const QJsonValue &id : vector.value(QStringLiteral("evidence")).toArray())
        evidence.append(QJsonObject{{QStringLiteral("capability"), id}, {QStringLiteral("status"), QStringLiteral("AVAILABLE")}});
    return Capabilities::fromReplies({{QStringLiteral("type"), QStringLiteral("report")}, {QStringLiteral("providers"), providers}},
                                     {{QStringLiteral("type"), QStringLiteral("report")}, {QStringLiteral("report"), QJsonObject{{QStringLiteral("evidence"), evidence}}}},
                                     HostResources::fromJson(vector.value(QStringLiteral("host")).toObject()));
}

static Request requestFor(const QJsonObject &vector)
{
    const QJsonObject r = vector.value(QStringLiteral("request")).toObject();
    Request request;
    request.answers = r.value(QStringLiteral("answers")).toObject();
    request.provider = r.value(QStringLiteral("provider")).toString();
    request.preset = r.value(QStringLiteral("preset")).toString();
    request.name = r.value(QStringLiteral("name")).toString();
    if (r.contains(QStringLiteral("resources"))) request.resources = Resources::fromJson(r.value(QStringLiteral("resources")).toObject());
    return request;
}

class PlanTest : public QObject
{
    Q_OBJECT

private:
    QJsonArray vectors() const { return readObject(QStringLiteral(PLAN_CONTRACT_DIR "/vectors/resolution.json")).value(QStringLiteral("vectors")).toArray(); }

private Q_SLOTS:
    void selectedFamilyConstrainsProviderSelection()
    {
        const QJsonObject host{{"threads", 16}, {"memoryMiB", 32768}, {"diskFreeGiB", 200}};
        const QJsonObject vector{{"host", host}, {"providers", QJsonObject{{"podman-user", "AVAILABLE"}, {"libvirt-session", "AVAILABLE"}}},
                                 {"evidence", QJsonArray{"KVM_DEVICE"}}};
        const Capabilities caps = capabilitiesFor(vector);
        Request request;
        request.answers = QJsonObject{{"workload", "service"}, {"os", "linux"}, {"display", "none"}, {"files", "none"},
                                      {"network", "internet"}, {"devices", QJsonArray{}}, {"persistence", "keep"}, {"trust", "trusted"}};
        request.name = "sample";
        const Planner planner;
        request.family = "container";
        const Plan container = planner.plan(request, caps);
        QVERIFY2(container.ready(), qPrintable(container.status));
        QCOMPARE(container.family, QStringLiteral("container"));
        QCOMPARE(container.provider, QStringLiteral("podman-user"));
        request.family = "vm";
        const Plan vm = planner.plan(request, caps);
        QVERIFY2(vm.ready(), qPrintable(vm.status));
        QCOMPARE(vm.provider, QStringLiteral("libvirt-session"));
        request.provider = "podman-user";
        QCOMPARE(planner.plan(request, caps).status, QStringLiteral("invalid"));
        request.provider.clear();
        request.family = "unsupported";
        QCOMPARE(planner.plan(request, caps).status, QStringLiteral("invalid"));
    }

    void theBuiltInContractIsTheCheckedInOne()
    {
        QString error;
        const std::optional<Contract> fromDisk = Contract::load(QStringLiteral(PLAN_CONTRACT_DIR), &error);
        QVERIFY2(fromDisk, qPrintable(error));
        const Contract &builtin = Contract::builtin();
        QCOMPARE(builtin.version(), 1);
        QCOMPARE(fromDisk->version(), builtin.version());
        QCOMPARE(fromDisk->questions().size(), builtin.questions().size());
        QCOMPARE(fromDisk->providers().size(), builtin.providers().size());
        QCOMPARE(fromDisk->errorCodes(), builtin.errorCodes());
    }

    void theContractHoldsTogether()
    {
        const Contract &c = Contract::builtin();
        QSet<QString> ids, keys;
        for (const Question &q : c.questions()) {
            QVERIFY2(!ids.contains(q.id), qPrintable(q.id));
            QVERIFY2(!keys.contains(q.key), qPrintable(q.key));
            ids.insert(q.id);
            keys.insert(q.key);
            QVERIFY2(!q.choices.isEmpty(), qPrintable(q.id));
            for (const Choice &choice : q.choices) {
                QVERIFY2(!choice.need.isEmpty(), qPrintable(q.id + QLatin1Char('/') + choice.id));
                for (const Implication &imp : choice.implies) {
                    const Question *target = c.questionForKey(imp.key);
                    QVERIFY2(target, qPrintable(imp.key));
                    QVERIFY2(!imp.reason.isEmpty(), qPrintable(choice.id + QLatin1Char('/') + imp.key));
                    const QJsonArray values = imp.value.isArray() ? imp.value.toArray() : QJsonArray{imp.value};
                    for (const QJsonValue &v : values) QVERIFY2(target->choice(v.toString()), qPrintable(choice.id + QLatin1Char('/') + v.toString()));
                }
            }
        }
        QSet<QString> panelCapabilities;
        for (const ProviderDescriptor &p : c.providers()) {
            QVERIFY2(c.isolationStrength(p.isolation) > 0, qPrintable(p.id));
            QVERIFY2(QStringList({QStringLiteral("integrated-create"), QStringLiteral("vm"), QStringLiteral("distrobox-create")}).contains(p.create), qPrintable(p.id));
            for (const QString &key : {QStringLiteral("workload"), QStringLiteral("os"), QStringLiteral("display"), QStringLiteral("files"),
                                       QStringLiteral("network"), QStringLiteral("devices"), QStringLiteral("persistence")}) {
                const Question *q = c.questionForKey(key);
                QVERIFY(q);
                for (const QString &value : p.supported(key)) QVERIFY2(q->choice(value), qPrintable(p.id + QLatin1Char('/') + key + QLatin1Char('/') + value));
            }
            for (auto it = p.needsEvidence.begin(); it != p.needsEvidence.end(); ++it) {
                const QStringList parts = it.key().split(QLatin1Char(':'));
                QCOMPARE(parts.size(), 2);
                QVERIFY2(c.questionForKey(parts.at(0)) && c.questionForKey(parts.at(0))->choice(parts.at(1)), qPrintable(it.key()));
                for (const QString &e : it.value()) QVERIFY2(c.evidenceLabel(e) != e, qPrintable(e));
            }
            for (auto it = p.warnWithout.begin(); it != p.warnWithout.end(); ++it) QVERIFY2(c.errorCodes().contains(it.value()), qPrintable(it.value()));
            // A refusal names a real answer, with a real reason, and the provider does not also claim to support it.
            for (auto it = p.refuses.begin(); it != p.refuses.end(); ++it) {
                const QStringList parts = it.key().split(QLatin1Char(':'));
                QCOMPARE(parts.size(), 2);
                QVERIFY2(c.questionForKey(parts.at(0)) && c.questionForKey(parts.at(0))->choice(parts.at(1)), qPrintable(it.key()));
                QVERIFY2(c.errorCodes().contains(it.value()), qPrintable(it.value()));
                QVERIFY2(!p.supported(parts.at(0)).contains(parts.at(1)), qPrintable(p.id + QLatin1Char('/') + it.key()));
            }
            for (const QString &l : {QStringLiteral("cpu"), QStringLiteral("memory"), QStringLiteral("disk")}) QVERIFY2(p.limits.contains(l), qPrintable(p.id + QLatin1Char('/') + l));
            for (const QString &cap : p.panels) panelCapabilities.insert(cap);
            QVERIFY2(c.osRequirement(p.family, p.os.value(0)), qPrintable(p.id));
        }
        // Every panel can appear for at least one provider.
        for (const Panel &panel : c.panels()) {
            for (const QString &need : panel.needs) {
                bool met = false;
                for (const QString &alt : need.split(QLatin1Char('|'))) met = met || panelCapabilities.contains(alt);
                QVERIFY2(met, qPrintable(panel.id + QLatin1Char('/') + need));
            }
        }
        // One default image per family and system.
        QMap<QString, int> defaults;
        for (const ImageEntry &image : c.images()) if (image.isDefault) defaults[image.family + QLatin1Char(':') + image.os]++;
        for (auto it = defaults.begin(); it != defaults.end(); ++it) QCOMPARE(it.value(), 1);
        QVERIFY(defaults.contains(QStringLiteral("container:linux")));
        for (const QString &preset : c.presets()) QVERIFY(!preset.isEmpty());
        QVERIFY(c.presets().contains(c.defaultPreset()));
    }

    void everyErrorCodeTheCodeUsesIsInTheContract()
    {
        // The library's own sources name codes as string literals; each must be in errors.json with a key and text.
        const Contract &c = Contract::builtin();
        const QRegularExpression code(QStringLiteral("\"(PLAN_[A-Z_]+)\""));
        QSet<QString> used;
        for (const QString &file : {QStringLiteral(PLAN_SOURCE_DIR "/src/Planner.cpp"), QStringLiteral(PLAN_SOURCE_DIR "/src/Contract.cpp")}) {
            QFile f(file);
            QVERIFY(f.open(QIODevice::ReadOnly));
            auto it = code.globalMatch(QString::fromUtf8(f.readAll()));
            while (it.hasNext()) used.insert(it.next().captured(1));
        }
        QVERIFY(used.size() > 10);
        for (const QString &u : used) {
            QVERIFY2(c.errorCodes().contains(u), qPrintable(u));
            QVERIFY2(c.errorTranslationKey(u).startsWith(QLatin1String("plan.")), qPrintable(u));
        }
        for (const QString &u : c.errorCodes()) {
            const ValidationResult m = c.message(u, {QStringLiteral("A"), QStringLiteral("B"), QStringLiteral("C"), QStringLiteral("D")});
            QVERIFY2(!m.text.contains(QRegularExpression(QStringLiteral("%[0-9]"))), qPrintable(m.text));
        }
        // An argument that looks like a placeholder is left as it is.
        QCOMPARE(c.message(QStringLiteral("PLAN_PROVIDER_CANNOT"), {QStringLiteral("%2"), QStringLiteral("x")}).text, QStringLiteral("%2 cannot x."));
    }

    void theVectors_data()
    {
        QTest::addColumn<QJsonObject>("vector");
        const QJsonArray list = vectors();
        QVERIFY(list.size() >= 20);
        for (const QJsonValue &v : list) QTest::newRow(qPrintable(v.toObject().value(QStringLiteral("name")).toString())) << v.toObject();
    }

    void theVectors()
    {
        QFETCH(QJsonObject, vector);
        const Planner planner;
        const Plan plan = planner.plan(requestFor(vector), capabilitiesFor(vector));
        const QJsonObject actual = plan.toJson();
        const QJsonObject expect = vector.value(QStringLiteral("expect")).toObject();
        const QByteArray dump = QJsonDocument(actual).toJson(QJsonDocument::Indented);
        auto check = [&](bool ok, const QString &what) { if (!ok) qWarning().noquote() << dump; QVERIFY2(ok, qPrintable(what)); };

        for (const char *key : {"status", "provider", "isolation", "create", "providerOrigin", "preset"}) {
            if (!expect.contains(QLatin1String(key))) continue;
            check(actual.value(QLatin1String(key)) == expect.value(QLatin1String(key)),
                  QStringLiteral("%1: expected %2, got %3").arg(QLatin1String(key), expect.value(QLatin1String(key)).toString(), actual.value(QLatin1String(key)).toString()));
        }
        if (expect.contains(QStringLiteral("ask"))) check(strings(actual.value(QStringLiteral("ask"))) == strings(expect.value(QStringLiteral("ask"))), QStringLiteral("ask"));
        if (expect.contains(QStringLiteral("errors"))) {
            const QStringList got = codes(actual.value(QStringLiteral("errors")).toArray());
            check(got == strings(expect.value(QStringLiteral("errors"))), QStringLiteral("errors: ") + got.join(QLatin1Char(',')));
        }
        const QStringList warnings = codes(actual.value(QStringLiteral("warnings")).toArray());
        for (const QString &w : strings(expect.value(QStringLiteral("warnings")))) check(warnings.contains(w), QStringLiteral("warning ") + w);
        for (const QString &w : strings(expect.value(QStringLiteral("noWarnings")))) check(!warnings.contains(w), QStringLiteral("no warning ") + w);
        const QJsonObject reqs = actual.value(QStringLiteral("requirements")).toObject();
        for (const char *origin : {"inferred", "answered"}) {
            const QJsonObject want = expect.value(QLatin1String(origin)).toObject();
            for (auto it = want.begin(); it != want.end(); ++it) {
                const QJsonObject r = reqs.value(it.key()).toObject();
                check(r.value(QStringLiteral("value")) == it.value() && r.value(QStringLiteral("origin")).toString() == QLatin1String(origin),
                      QStringLiteral("%1 %2").arg(QLatin1String(origin), it.key()));
                if (QLatin1String(origin) == QLatin1String("inferred")) check(!r.value(QStringLiteral("reason")).toString().isEmpty(), QStringLiteral("reason for ") + it.key());
            }
        }
        if (expect.contains(QStringLiteral("reasonContains")))
            check(actual.value(QStringLiteral("reason")).toString().contains(expect.value(QStringLiteral("reasonContains")).toString()), QStringLiteral("reason"));
        for (const char *key : {"resources", "presets", "enforced"})
            if (expect.contains(QLatin1String(key))) check(actual.value(QLatin1String(key)) == expect.value(QLatin1String(key)), QLatin1String(key));
        if (expect.contains(QStringLiteral("tie"))) check(strings(actual.value(QStringLiteral("tie"))) == strings(expect.value(QStringLiteral("tie"))), QStringLiteral("tie"));
        if (expect.contains(QStringLiteral("tieMatters"))) check(actual.value(QStringLiteral("tieMatters")) == expect.value(QStringLiteral("tieMatters")), QStringLiteral("tieMatters"));
        const QJsonObject visible = expect.value(QStringLiteral("visible")).toObject();
        for (auto it = visible.begin(); it != visible.end(); ++it)
            check(planner.visibleQuestions(plan, *uiModeFromName(it.key())) == strings(it.value()), QStringLiteral("visible in ") + it.key());
        const QJsonObject candidateReason = expect.value(QStringLiteral("candidateReason")).toObject();
        for (auto it = candidateReason.begin(); it != candidateReason.end(); ++it) {
            bool found = false;
            for (const QJsonValue &c : actual.value(QStringLiteral("candidates")).toArray())
                if (c.toObject().value(QStringLiteral("provider")).toString() == it.key())
                    found = codes(c.toObject().value(QStringLiteral("reasons")).toArray()).contains(it.value().toString());
            check(found, QStringLiteral("candidate reason for ") + it.key());
        }
        if (expect.contains(QStringLiteral("conflict"))) {
            const QJsonObject want = expect.value(QStringLiteral("conflict")).toObject();
            const QJsonObject got = actual.value(QStringLiteral("conflict")).toObject();
            check(!got.isEmpty(), QStringLiteral("a conflict"));
            const QJsonObject problem = got.value(QStringLiteral("problem")).toObject();
            check(problem.value(QStringLiteral("code")) == want.value(QStringLiteral("code")), QStringLiteral("conflict code"));
            check(!problem.value(QStringLiteral("text")).toString().isEmpty() && !problem.value(QStringLiteral("text")).toString().contains(QLatin1Char('%')), QStringLiteral("conflict text"));
            if (want.contains(QStringLiteral("closest"))) check(got.value(QStringLiteral("closest")) == want.value(QStringLiteral("closest")), QStringLiteral("closest"));
            const QStringList blocking = strings(got.value(QStringLiteral("blocking")));
            for (const QString &b : strings(want.value(QStringLiteral("blocking")))) check(blocking.contains(b), QStringLiteral("blocking ") + b);
            const QJsonArray resolutions = got.value(QStringLiteral("resolutions")).toArray();
            for (const QJsonValue &w : want.value(QStringLiteral("resolutions")).toArray()) {
                bool found = false;
                for (const QJsonValue &r : resolutions)
                    found = found || (r.toObject().value(QStringLiteral("key")) == w.toObject().value(QStringLiteral("key"))
                                      && r.toObject().value(QStringLiteral("value")) == w.toObject().value(QStringLiteral("value")));
                check(found, QStringLiteral("resolution %1=%2").arg(w.toObject().value(QStringLiteral("key")).toString(), w.toObject().value(QStringLiteral("value")).toString()));
            }
            // Each blocked answer carries its own alternatives, all of them, and the original answers are untouched.
            const QJsonObject wantChoices = want.value(QStringLiteral("choices")).toObject();
            const QJsonArray gotChoices = got.value(QStringLiteral("choices")).toArray();
            if (!wantChoices.isEmpty()) check(gotChoices.size() == wantChoices.size(), QStringLiteral("choice count"));
            for (auto it = wantChoices.begin(); it != wantChoices.end(); ++it) {
                bool seen = false;
                for (const QJsonValue &c : gotChoices) {
                    if (c.toObject().value(QStringLiteral("key")).toString() != it.key()) continue;
                    seen = true;
                    QStringList have;
                    for (const QJsonValue &a : c.toObject().value(QStringLiteral("alternatives")).toArray()) have.append(a.toObject().value(QStringLiteral("value")).toString());
                    QStringList wanted = strings(QJsonValue(it.value()));
                    have.sort();
                    wanted.sort();
                    check(have == wanted, QStringLiteral("alternatives for ") + it.key());
                    check(!c.toObject().value(QStringLiteral("reasons")).toArray().isEmpty(), QStringLiteral("a reason for ") + it.key());
                }
                check(seen, QStringLiteral("choice ") + it.key());
            }
            if (want.contains(QStringLiteral("resolutionCount"))) check(resolutions.size() == want.value(QStringLiteral("resolutionCount")).toInt(), QStringLiteral("resolution count"));
            // A conflict never names a provider: nothing is picked behind the person's back.
            check(actual.value(QStringLiteral("provider")).toString().isEmpty(), QStringLiteral("no provider in a conflict"));
        }
        // Every message the plan carries is filled in.
        for (const char *list : {"warnings", "errors"})
            for (const QJsonValue &m : actual.value(QLatin1String(list)).toArray())
                check(!m.toObject().value(QStringLiteral("text")).toString().contains(QRegularExpression(QStringLiteral("%[0-9]"))), QLatin1String(list));
    }

    void theSameRequestGivesTheSamePlanInEveryMode()
    {
        // The plan does not depend on the mode; modes only change which questions are shown.
        const Planner planner;
        const QJsonObject vector = vectors().at(1).toObject();
        const Plan first = planner.plan(requestFor(vector), capabilitiesFor(vector));
        const Plan second = planner.plan(requestFor(vector), capabilitiesFor(vector));
        QCOMPARE(first.toJson(), second.toJson());
        const QStringList simple = planner.visibleQuestions(first, UiMode::Simple);
        const QStringList intermediate = planner.visibleQuestions(first, UiMode::Intermediate);
        const QStringList advanced = planner.visibleQuestions(first, UiMode::Advanced);
        for (const QString &id : simple) QVERIFY(intermediate.contains(id));
        for (const QString &id : intermediate) QVERIFY(advanced.contains(id));
        QVERIFY(simple.size() < intermediate.size());
        QVERIFY(advanced.contains(QStringLiteral("provider")));
        QVERIFY(uiModeFromName(uiModeName(UiMode::Intermediate)) == UiMode::Intermediate);
        QVERIFY(!uiModeFromName(QStringLiteral("expert")));
    }

    void anAnsweredQuestionStaysAnsweredWhenAnotherChanges()
    {
        const Planner planner;
        const QJsonObject vector = vectors().at(0).toObject();
        Request request = requestFor(vector);
        request.answers.insert(QStringLiteral("display"), QStringLiteral("none"));
        const Plan plan = planner.plan(request, capabilitiesFor(vector));
        QCOMPARE(plan.requirements.value(QStringLiteral("display")).origin, QStringLiteral("answered"));
        QCOMPARE(plan.requirements.value(QStringLiteral("os")).origin, QStringLiteral("inferred"));
        // Without app windows a virtual machine can run it, so the stronger boundary wins.
        QCOMPARE(plan.provider, QStringLiteral("libvirt-session"));
        QCOMPARE(plan.isolation, QStringLiteral("separate-computer"));
    }

    void createRequestsUseTheServicesOwnSpecs()
    {
        const QJsonObject fixtures = readObject(QStringLiteral(SPEC_FIXTURES));
        QVERIFY(!fixtures.isEmpty());
        const Planner planner;
        const QJsonArray list = vectors();
        QString error;

        // A container plan becomes an integrated-create spec with exactly the keys the service decodes.
        const QJsonObject first = list.at(0).toObject();
        const Plan container = planner.plan(requestFor(first), capabilitiesFor(first));
        QVERIFY(container.ready());
        CreateInput input;
        input.name = QStringLiteral("box");
        const QJsonObject made = planner.createRequest(container, input, &error);
        QVERIFY2(error.isEmpty(), qPrintable(error));
        QCOMPARE(made.value(QStringLiteral("op")).toString(), QStringLiteral("integrated-create"));
        const QJsonObject spec = made.value(QStringLiteral("spec")).toObject();
        QCOMPARE(QStringList(spec.keys()), QStringList(fixtures.value(QStringLiteral("container")).toObject().value(QStringLiteral("default")).toObject().keys()));
        QCOMPARE(spec.value(QStringLiteral("image")).toString(), QStringLiteral("registry.fedoraproject.org/fedora-toolbox:44"));
        QCOMPARE(spec.value(QStringLiteral("display")).toBool(), true);
        QCOMPARE(spec.value(QStringLiteral("audio")).toBool(), true);
        QCOMPARE(spec.value(QStringLiteral("network")).toString(), QStringLiteral("DEFAULT"));
        QCOMPARE(spec.value(QStringLiteral("limits")).toObject().value(QStringLiteral("memoryMiB")).toInteger(), 2048);

        // A VM plan uses only keys some fixture spec has.
        QSet<QString> vmKeys;
        const QJsonObject vms = fixtures.value(QStringLiteral("vm")).toObject();
        for (const QJsonValue &v : vms) for (const QString &k : v.toObject().keys()) vmKeys.insert(k);
        for (const QJsonValue &v : fixtures.value(QStringLiteral("vmPlan")).toObject()) for (const QString &k : v.toObject().keys()) vmKeys.insert(k);
        for (const QJsonValue &v : list) {
            const QJsonObject vector = v.toObject();
            const Plan plan = planner.plan(requestFor(vector), capabilitiesFor(vector));
            if (!plan.ready() || plan.create != QLatin1String("vm")) continue;
            CreateInput vmInput;
            vmInput.name = QStringLiteral("w");
            vmInput.diskPath = QStringLiteral("/data/disks/w.qcow2");
            vmInput.installer = QStringLiteral("/iso/installer.iso");
            vmInput.runtimeDir = QStringLiteral("/run/user/1000");
            const QJsonObject vmSpec = planner.createRequest(plan, vmInput, &error).value(QStringLiteral("spec")).toObject();
            QVERIFY2(error.isEmpty(), qPrintable(error));
            for (const QString &k : vmSpec.keys()) QVERIFY2(vmKeys.contains(k), qPrintable(k));
            QCOMPARE(vmSpec.value(QStringLiteral("cpus")).toInt(), plan.resources.cpu);
            QCOMPARE(vmSpec.value(QStringLiteral("disks")).toArray().size(), 2);
        }

        // Not ready, or a bad name: no request.
        const QJsonObject conflict = list.at(3).toObject();
        QVERIFY(planner.createRequest(planner.plan(requestFor(conflict), capabilitiesFor(conflict)), input, &error).isEmpty());
        QVERIFY(!error.isEmpty());
        error.clear();
        input.name = QStringLiteral("two words");
        QVERIFY(planner.createRequest(container, input, &error).isEmpty());
        QVERIFY(!error.isEmpty());
    }

    // Whole home is an access level in the request, never a path: the service resolves the real home of the user it runs as.
    void wholeHomeAndHostServicesBecomeAnAccessLevelAndABridgeNotAPath()
    {
        const Planner planner;
        QJsonObject vector;
        for (const QJsonValue &v : vectors())
            if (v.toObject().value(QStringLiteral("name")).toString().startsWith(QStringLiteral("whole OS, full desktop, whole home"))) vector = v.toObject();
        QVERIFY(!vector.isEmpty());
        const Plan plan = planner.plan(requestFor(vector), capabilitiesFor(vector));
        QVERIFY(plan.ready());
        QCOMPARE(plan.provider, QStringLiteral("libvirt-session"));
        CreateInput input;
        input.name = QStringLiteral("whole-os");
        input.diskPath = QStringLiteral("/data/disks/whole-os.qcow2");
        input.installer = QStringLiteral("/iso/installer.iso");
        input.bridge = QStringLiteral("virbr0");
        // Even a client that has folders on hand must not turn the home folder into a share path.
        input.folders.append({QDir::homePath() + QStringLiteral("/Documents"), true});
        QString error;
        const QJsonObject made = planner.createRequest(plan, input, &error);
        QVERIFY2(error.isEmpty(), qPrintable(error));
        const QJsonObject spec = made.value(QStringLiteral("spec")).toObject();
        QCOMPARE(spec.value(QStringLiteral("home")).toString(), QStringLiteral("READ_WRITE"));
        QCOMPARE(spec.value(QStringLiteral("network")).toString(), QStringLiteral("BRIDGE"));
        QCOMPARE(spec.value(QStringLiteral("bridge")).toString(), QStringLiteral("virbr0"));
        QCOMPARE(spec.value(QStringLiteral("display")).toString(), QStringLiteral("SPICE"));
        QVERIFY(!spec.contains(QStringLiteral("shares")));
        QVERIFY(!QJsonDocument(spec).toJson().contains(QDir::homePath().toUtf8()));

        // Read only is its own choice and stays read only.
        QJsonObject readOnly = vector;
        QJsonObject request = readOnly.value(QStringLiteral("request")).toObject();
        QJsonObject answers = request.value(QStringLiteral("answers")).toObject();
        answers.insert(QStringLiteral("files"), QStringLiteral("home-read"));
        request.insert(QStringLiteral("answers"), answers);
        readOnly.insert(QStringLiteral("request"), request);
        const Plan roPlan = planner.plan(requestFor(readOnly), capabilitiesFor(readOnly));
        QVERIFY(roPlan.ready());
        QCOMPARE(planner.createRequest(roPlan, input, &error).value(QStringLiteral("spec")).toObject().value(QStringLiteral("home")).toString(), QStringLiteral("READ_ONLY"));

        // Without virtiofsd or the bridge helper the request is a conflict that says what is missing; nothing is dropped.
        QJsonObject missing = vector;
        missing.insert(QStringLiteral("evidence"), QJsonArray{QStringLiteral("KVM_DEVICE"), QStringLiteral("OVMF_UEFI"), QStringLiteral("SWTPM"), QStringLiteral("SPICE")});
        const Plan blocked = planner.plan(requestFor(missing), capabilitiesFor(missing));
        QCOMPARE(blocked.status, QStringLiteral("conflict"));
        QStringList texts;
        for (const ConflictChoice &c : blocked.conflict->choices) for (const ValidationResult &r : c.reasons) texts.append(r.text);
        QVERIFY2(texts.join(QLatin1Char(' ')).contains(QStringLiteral("virtiofsd")), qPrintable(texts.join(QLatin1Char(' '))));
        QVERIFY2(texts.join(QLatin1Char(' ')).contains(QStringLiteral("bridge helper")), qPrintable(texts.join(QLatin1Char(' '))));
        QCOMPARE(blocked.requirements.value(QStringLiteral("files")).value.toString(), QStringLiteral("home"));
    }

    // The vector for a whole OS with whole home, with libvirt (system) reported available, and optionally chosen by hand.
    // The service refuses shared folders, home access and (here) sound on qemu:///system, and the plan says so itself.
    QJsonObject systemVector(const QString &files, const QStringList &devices, bool chooseSystem) const
    {
        QJsonObject vector;
        for (const QJsonValue &v : vectors())
            if (v.toObject().value(QStringLiteral("name")).toString().startsWith(QStringLiteral("whole OS, full desktop, whole home"))) vector = v.toObject();
        QJsonObject providers = vector.value(QStringLiteral("providers")).toObject();
        providers.insert(QStringLiteral("libvirt-system"), QStringLiteral("AVAILABLE"));
        vector.insert(QStringLiteral("providers"), providers);
        QJsonArray evidence = vector.value(QStringLiteral("evidence")).toArray();
        evidence.append(QStringLiteral("VIRTIOFS_TRANSLATE_IDS"));
        evidence.append(QStringLiteral("VIRTIOFS_READONLY"));
        vector.insert(QStringLiteral("evidence"), evidence);
        QJsonObject request = vector.value(QStringLiteral("request")).toObject();
        QJsonObject answers = request.value(QStringLiteral("answers")).toObject();
        answers.insert(QStringLiteral("files"), files);
        answers.insert(QStringLiteral("network"), QStringLiteral("internet"));
        answers.insert(QStringLiteral("devices"), QJsonArray::fromStringList(devices));
        request.insert(QStringLiteral("answers"), answers);
        if (chooseSystem) request.insert(QStringLiteral("provider"), QStringLiteral("libvirt-system"));
        vector.insert(QStringLiteral("request"), request);
        return vector;
    }

    void firstBootAndDiscardReachTheVmRequest()
    {
        const Planner planner;
        auto vector = systemVector("home-read", {}, true);
        Request request = requestFor(vector);
        request.answers.insert("persistence", "discard");
        const Plan plan = planner.plan(request, capabilitiesFor(vector));
        QVERIFY(plan.ready());
        CreateInput input;
        input.name = "test-vm";
        input.diskPath = "/images/test-vm.qcow2";
        input.initializeShares = true;
        input.installGuestAgent = true;
        QString error;
        const auto spec = planner.createRequest(plan, input, &error).value("spec").toObject();
        QVERIFY2(spec.value("discardDiskChanges").toBool(), qPrintable(error));
        const auto seed = spec.value("provisioning").toObject();
        QVERIFY(seed.value("mountHome").toBool());
        QVERIFY(seed.value("installGuestAgent").toBool());
        QCOMPARE(seed.value("seedIsoPath").toString(), input.diskPath + ".cidata.iso");
    }

    QStringList reasonCodesOf(const Plan &plan, const QString &provider) const
    {
        QStringList out;
        for (const Candidate &c : plan.candidates)
            if (c.provider == provider) for (const ValidationResult &r : c.reasons) out.append(r.code);
        return out;
    }

    // System libvirt composes shares with the VM. The plan retains the answers and discloses the ID squash.
    void aSystemProviderOffersSharesAndKeepsTheAnswers()
    {
        const Planner planner;
        for (const QString &files : {QStringLiteral("home"), QStringLiteral("home-read"), QStringLiteral("chosen-read"), QStringLiteral("chosen-write")}) {
            const QJsonObject vector = systemVector(files, {}, true);
            const Plan plan = planner.plan(requestFor(vector), capabilitiesFor(vector));
            QVERIFY2(plan.ready(), qPrintable(files + QLatin1Char(' ') + plan.status));
            QCOMPARE(plan.provider, QStringLiteral("libvirt-system"));
            QCOMPARE(plan.requirements.value(QStringLiteral("files")).value.toString(), files);
            QCOMPARE(plan.requirements.value(QStringLiteral("files")).origin, QStringLiteral("answered"));
            QVERIFY2(codes(plan.toJson().value(QStringLiteral("warnings")).toArray()).contains(QStringLiteral("PLAN_SYSTEM_SHARE_SQUASHED")), qPrintable(files));

            // Missing translation or read-only support is a real blocker, never a silent change of access.
            for (const QString &missing : {QStringLiteral("VIRTIOFS_TRANSLATE_IDS"), QStringLiteral("VIRTIOFS_READONLY")}) {
                if (missing == QLatin1String("VIRTIOFS_READONLY") && files != QLatin1String("home-read") && files != QLatin1String("chosen-read")) continue;
                QJsonObject blocked = vector;
                QJsonArray evidence;
                for (const QJsonValue &v : vector.value(QStringLiteral("evidence")).toArray()) if (v.toString() != missing) evidence.append(v);
                blocked.insert(QStringLiteral("evidence"), evidence);
                const Plan rejected = planner.plan(requestFor(blocked), capabilitiesFor(blocked));
                QVERIFY2(!rejected.ready(), qPrintable(files + QLatin1Char(' ') + missing));
                QVERIFY(reasonCodesOf(rejected, QStringLiteral("libvirt-system")).contains(QStringLiteral("PLAN_MISSING_EVIDENCE")));
            }
        }
        const QJsonObject sound = systemVector(QStringLiteral("home"), {QStringLiteral("sound")}, true);
        const Plan withSound = planner.plan(requestFor(sound), capabilitiesFor(sound));
        QVERIFY(withSound.ready());
        QVERIFY(codes(withSound.toJson().value(QStringLiteral("warnings")).toArray()).contains(QStringLiteral("PLAN_SYSTEM_SPICE_SOUND")));
        CreateInput soundInput;
        soundInput.name = QStringLiteral("sound-vm");
        soundInput.diskPath = QStringLiteral("/var/lib/libvirt/images/sound-vm.qcow2");
        QString soundError;
        const QJsonObject soundSpec = planner.createRequest(withSound, soundInput, &soundError).value(QStringLiteral("spec")).toObject();
        QVERIFY2(soundError.isEmpty(), qPrintable(soundError));
        QVERIFY(soundSpec.value(QStringLiteral("spiceAudio")).toBool());
        QVERIFY(!soundSpec.contains(QStringLiteral("pipewireRuntimeDir")));
        QJsonObject headless = sound;
        QJsonObject request = headless.value(QStringLiteral("request")).toObject();
        QJsonObject answers = request.value(QStringLiteral("answers")).toObject();
        answers.insert(QStringLiteral("display"), QStringLiteral("none"));
        request.insert(QStringLiteral("answers"), answers);
        headless.insert(QStringLiteral("request"), request);
        const Plan noDisplay = planner.plan(requestFor(headless), capabilitiesFor(headless));
        QVERIFY(!noDisplay.ready());
        QVERIFY(codes(noDisplay.toJson().value(QStringLiteral("errors")).toArray()).contains(QStringLiteral("PLAN_SYSTEM_SOUND_REFUSED")));
        QJsonObject noSession = systemVector(QStringLiteral("home"), {}, false);
        QJsonObject providers = noSession.value(QStringLiteral("providers")).toObject();
        providers.insert(QStringLiteral("libvirt-session"), QStringLiteral("NOT_INSTALLED"));
        noSession.insert(QStringLiteral("providers"), providers);
        const Plan automatic = planner.plan(requestFor(noSession), capabilitiesFor(noSession));
        QVERIFY(automatic.ready());
        QCOMPARE(automatic.provider, QStringLiteral("libvirt-system"));
    }

    // A VM vector asking for [devices] on [provider], with [evidence] added to what the host reports.
    QJsonObject deviceVector(const QString &provider, const QStringList &devices, const QStringList &evidence,
                             const QString &display = QStringLiteral("full-desktop"), const QString &os = QStringLiteral("linux")) const
    {
        QJsonObject vector = systemVector(QStringLiteral("none"), devices, provider == QLatin1String("libvirt-system"));
        QJsonArray list = vector.value(QStringLiteral("evidence")).toArray();
        for (const QString &id : evidence) list.append(id);
        vector.insert(QStringLiteral("evidence"), list);
        QJsonObject request = vector.value(QStringLiteral("request")).toObject();
        request.insert(QStringLiteral("provider"), provider);
        QJsonObject answers = request.value(QStringLiteral("answers")).toObject();
        answers.insert(QStringLiteral("display"), display);
        answers.insert(QStringLiteral("os"), os);
        request.insert(QStringLiteral("answers"), answers);
        vector.insert(QStringLiteral("request"), request);
        return vector;
    }

    QStringList withoutId(QStringList list, const QString &id) const
    {
        list.removeAll(id);
        return list;
    }

    // What each libvirt provider really carries: only the graphics card needs the session connection; the microphone (PipeWire on
    // the session, the SPICE record channel on the system connection), a USB camera (as its whole USB device) and USB work on
    // both. Every answer is kept, and each refusal says why, never a quiet drop.
    void vmProvidersOfferOnlyTheDevicesLibvirtCanCarry()
    {
        const Planner planner;
        const QStringList all{QStringLiteral("PIPEWIRE_SOCKET"), QStringLiteral("USB_DEVICE"), QStringLiteral("VIDEO_DEVICE"), QStringLiteral("DRI_RENDER_NODE"), QStringLiteral("VIRTIO_GL")};
        const QList<QPair<QString, QStringList>> refused = {
            {QStringLiteral("libvirt-system"), {QStringLiteral("gpu")}},
            {QStringLiteral("libvirt-system"), {QStringLiteral("microphone"), QStringLiteral("gpu"), QStringLiteral("camera")}},
            {QStringLiteral("libvirt-system"), {QStringLiteral("sound"), QStringLiteral("usb"), QStringLiteral("gpu")}},
        };
        for (const auto &ask : refused) {
            const QJsonObject vector = deviceVector(ask.first, ask.second, all);
            const Plan plan = planner.plan(requestFor(vector), capabilitiesFor(vector));
            const QString what = ask.first + QLatin1Char(' ') + ask.second.join(QLatin1Char(','));
            QCOMPARE(plan.status, QStringLiteral("invalid"));
            QStringList expected;
            const QStringList offered = ask.first == QLatin1String("libvirt-system") ? QStringList{QStringLiteral("sound"), QStringLiteral("microphone"), QStringLiteral("camera"), QStringLiteral("usb")}
                                                                                      : QStringList{QStringLiteral("sound"), QStringLiteral("microphone"), QStringLiteral("camera"), QStringLiteral("gpu"), QStringLiteral("usb")};
            for (const QString &device : ask.second)
                if (!offered.contains(device)) expected.append(QStringLiteral("PLAN_PROVIDER_CANNOT"));
            QCOMPARE(codes(plan.toJson().value(QStringLiteral("errors")).toArray()), expected);
            // Device choices are a set; the contract normalizes them to its own stable order.
            const QJsonArray actualDevices = plan.requirements.value(QStringLiteral("devices")).value.toArray();
            QCOMPARE(actualDevices.size(), ask.second.size());
            for (const QString &device : ask.second) QVERIFY(actualDevices.contains(device));
            QVERIFY2(!plan.errors.isEmpty(), qPrintable(what));
        }

        // What each provider does carry plans, with all of its evidence...
        const QList<QPair<QString, QStringList>> carried = {
            {QStringLiteral("libvirt-session"), {QStringLiteral("sound")}},
            {QStringLiteral("libvirt-session"), {QStringLiteral("microphone")}},
            {QStringLiteral("libvirt-session"), {QStringLiteral("gpu")}},
            {QStringLiteral("libvirt-session"), {QStringLiteral("usb")}},
            {QStringLiteral("libvirt-session"), {QStringLiteral("camera")}},
            {QStringLiteral("libvirt-session"), {QStringLiteral("sound"), QStringLiteral("microphone"), QStringLiteral("camera"), QStringLiteral("gpu"), QStringLiteral("usb")}},
            {QStringLiteral("libvirt-system"), {QStringLiteral("usb")}},
            {QStringLiteral("libvirt-system"), {QStringLiteral("camera")}},
            {QStringLiteral("libvirt-system"), {QStringLiteral("microphone")}},
            {QStringLiteral("libvirt-system"), {QStringLiteral("sound"), QStringLiteral("usb")}},
            {QStringLiteral("libvirt-system"), {QStringLiteral("sound"), QStringLiteral("microphone"), QStringLiteral("camera"), QStringLiteral("usb")}},
        };
        for (const auto &ask : carried) {
            const QJsonObject vector = deviceVector(ask.first, ask.second, all);
            const Plan plan = planner.plan(requestFor(vector), capabilitiesFor(vector));
            QVERIFY2(plan.ready(), qPrintable(ask.first + QLatin1Char(' ') + ask.second.join(QLatin1Char(',')) + QLatin1Char(' ') + plan.status));
        }
        // ...and never when the host did not observe what it rests on: each answer needs its own evidence.
        // Each row is: provider, device, the evidence taken away.
        const QList<QStringList> needs = {
            {QStringLiteral("libvirt-session"), QStringLiteral("microphone"), QStringLiteral("PIPEWIRE_SOCKET")},
            {QStringLiteral("libvirt-session"), QStringLiteral("gpu"), QStringLiteral("DRI_RENDER_NODE")},
            {QStringLiteral("libvirt-session"), QStringLiteral("gpu"), QStringLiteral("VIRTIO_GL")},
            {QStringLiteral("libvirt-session"), QStringLiteral("usb"), QStringLiteral("USB_DEVICE")},
            {QStringLiteral("libvirt-system"), QStringLiteral("usb"), QStringLiteral("USB_DEVICE")},
            // A camera reaches a VM as a USB device, so it needs both the video node and the USB device.
            {QStringLiteral("libvirt-session"), QStringLiteral("camera"), QStringLiteral("VIDEO_DEVICE")},
            {QStringLiteral("libvirt-session"), QStringLiteral("camera"), QStringLiteral("USB_DEVICE")},
            {QStringLiteral("libvirt-system"), QStringLiteral("camera"), QStringLiteral("VIDEO_DEVICE")},
            {QStringLiteral("libvirt-system"), QStringLiteral("camera"), QStringLiteral("USB_DEVICE")},
        };
        for (const QStringList &need : needs) {
            const QJsonObject vector = deviceVector(need.at(0), {need.at(1)}, withoutId(all, need.at(2)));
            const Plan plan = planner.plan(requestFor(vector), capabilitiesFor(vector));
            const QString what = need.at(0) + QLatin1Char(' ') + need.at(1) + QLatin1String(" without ") + need.at(2);
            QVERIFY2(!plan.ready(), qPrintable(what));
            QVERIFY2(reasonCodesOf(plan, need.at(0)).contains(QStringLiteral("PLAN_MISSING_EVIDENCE")), qPrintable(what));
        }

        // The graphics card is virtio GPU through SPICE, and Windows has no driver for it: both limits are said, never dropped.
        const QJsonObject headless = deviceVector(QStringLiteral("libvirt-session"), {QStringLiteral("gpu")}, all, QStringLiteral("none"));
        QVERIFY(reasonCodesOf(planner.plan(requestFor(headless), capabilitiesFor(headless)), QStringLiteral("libvirt-session")).contains(QStringLiteral("PLAN_VM_GPU_NEEDS_DISPLAY")));
        const QJsonObject windows = deviceVector(QStringLiteral("libvirt-session"), {QStringLiteral("gpu")}, all, QStringLiteral("full-desktop"), QStringLiteral("windows"));
        const Plan windowsPlan = planner.plan(requestFor(windows), capabilitiesFor(windows));
        QVERIFY(!windowsPlan.ready());
        QVERIFY(reasonCodesOf(windowsPlan, QStringLiteral("libvirt-session")).contains(QStringLiteral("PLAN_VM_GPU_WINDOWS")));

        // A microphone alone comes with a sound device, and the plan says so; asked with sound, nothing extra is granted.
        const QJsonObject micOnly = deviceVector(QStringLiteral("libvirt-session"), {QStringLiteral("microphone")}, all);
        QVERIFY(codes(planner.plan(requestFor(micOnly), capabilitiesFor(micOnly)).toJson().value(QStringLiteral("warnings")).toArray()).contains(QStringLiteral("PLAN_VM_MICROPHONE_WITH_SOUND")));
        const QJsonObject micAndSound = deviceVector(QStringLiteral("libvirt-session"), {QStringLiteral("sound"), QStringLiteral("microphone")}, all);
        QVERIFY(!codes(planner.plan(requestFor(micAndSound), capabilitiesFor(micAndSound)).toJson().value(QStringLiteral("warnings")).toArray()).contains(QStringLiteral("PLAN_VM_MICROPHONE_WITH_SOUND")));

        // The microphone on the system connection travels through SPICE, so it needs a full desktop and says what that means;
        // a camera for any VM says it is handed over as the whole USB device.
        const QJsonObject systemMic = deviceVector(QStringLiteral("libvirt-system"), {QStringLiteral("microphone")}, all);
        const Plan systemMicPlan = planner.plan(requestFor(systemMic), capabilitiesFor(systemMic));
        QVERIFY2(systemMicPlan.ready(), qPrintable(systemMicPlan.status));
        QVERIFY(codes(systemMicPlan.toJson().value(QStringLiteral("warnings")).toArray()).contains(QStringLiteral("PLAN_SYSTEM_SPICE_MICROPHONE")));
        const QJsonObject systemMicHeadless = deviceVector(QStringLiteral("libvirt-system"), {QStringLiteral("microphone")}, all, QStringLiteral("none"));
        const Plan systemMicHeadlessPlan = planner.plan(requestFor(systemMicHeadless), capabilitiesFor(systemMicHeadless));
        QVERIFY(!systemMicHeadlessPlan.ready());
        QVERIFY(reasonCodesOf(systemMicHeadlessPlan, QStringLiteral("libvirt-system")).contains(QStringLiteral("PLAN_SYSTEM_MICROPHONE_REFUSED")));
        for (const QString &provider : {QStringLiteral("libvirt-session"), QStringLiteral("libvirt-system")}) {
            const QJsonObject withCamera = deviceVector(provider, {QStringLiteral("camera")}, all);
            QVERIFY(codes(planner.plan(requestFor(withCamera), capabilitiesFor(withCamera)).toJson().value(QStringLiteral("warnings")).toArray()).contains(QStringLiteral("PLAN_VM_CAMERA_WHOLE_USB")));
        }

        // Sound alone still plans on the session provider when nothing is chosen by hand.
        QJsonObject vector = systemVector(QStringLiteral("none"), {QStringLiteral("sound")}, false);
        const Plan sound = planner.plan(requestFor(vector), capabilitiesFor(vector));
        QVERIFY2(sound.ready(), qPrintable(sound.status));
        QCOMPARE(sound.provider, QStringLiteral("libvirt-session"));
    }

    // The VM request carries exactly the devices that were asked for and chosen, in the shape the daemon decodes.
    void aVmRequestCarriesTheChosenDevicesAndNothingElse()
    {
        const Planner planner;
        const QJsonObject fixtures = readObject(QStringLiteral(SPEC_FIXTURES)).value(QStringLiteral("vmPlan")).toObject();
        const QStringList all{QStringLiteral("PIPEWIRE_SOCKET"), QStringLiteral("USB_DEVICE"), QStringLiteral("VIDEO_DEVICE"), QStringLiteral("DRI_RENDER_NODE"), QStringLiteral("VIRTIO_GL")};
        const auto built = [&](const QStringList &ask, const CreateInput &input, QString *error) {
            const QJsonObject vector = deviceVector(QStringLiteral("libvirt-session"), ask, all);
            const Plan plan = planner.plan(requestFor(vector), capabilitiesFor(vector));
            return plan.ready() ? planner.createRequest(plan, input, error) : QJsonObject();
        };
        CreateInput input;
        input.name = QStringLiteral("devices");
        input.diskPath = QStringLiteral("/home/u/devices.qcow2");
        input.runtimeDir = QStringLiteral("/run/user/1000");
        QString error;

        // Nothing is attached unless asked: no device key, no microphone, the plain virtio card.
        QJsonObject spec = built({QStringLiteral("sound")}, input, &error).value(QStringLiteral("spec")).toObject();
        QVERIFY2(error.isEmpty(), qPrintable(error));
        QVERIFY(!spec.contains(QStringLiteral("usbDevices")) && !spec.contains(QStringLiteral("microphone")));
        QCOMPARE(spec.value(QStringLiteral("video")).toString(), QStringLiteral("VIRTIO"));

        // Microphone, graphics card and one chosen USB device, with the sound device they ride on.
        input.usbNode = QStringLiteral("/dev/bus/usb/001/002");
        spec = built({QStringLiteral("microphone"), QStringLiteral("gpu"), QStringLiteral("usb")}, input, &error).value(QStringLiteral("spec")).toObject();
        QVERIFY2(error.isEmpty(), qPrintable(error));
        QVERIFY(spec.value(QStringLiteral("microphone")).toBool());
        QCOMPARE(spec.value(QStringLiteral("pipewireRuntimeDir")).toString(), QStringLiteral("/run/user/1000"));
        QCOMPARE(spec.value(QStringLiteral("usbDevices")).toArray(), QJsonArray{QStringLiteral("/dev/bus/usb/001/002")});
        QCOMPARE(spec.value(QStringLiteral("video")).toString(), QStringLiteral("VIRTIO_3D"));
        QCOMPARE(spec.value(QStringLiteral("display")).toString(), QStringLiteral("SPICE"));
        QSet<QString> shape;
        for (const QString &key : fixtures.value(QStringLiteral("linux-home-read-only-microphone-usb")).toObject().keys()) shape.insert(key);
        for (const QString &key : fixtures.value(QStringLiteral("linux-home-read-only-gpu")).toObject().keys()) shape.insert(key);
        for (const QString &key : spec.keys()) QVERIFY2(shape.contains(key) || key == QLatin1String("pipewireRuntimeDir"), qPrintable(key));

        // Asked for with no choice, chosen without being asked, or not a listed node: no request at all.
        input.usbNode.clear();
        QVERIFY(built({QStringLiteral("usb")}, input, &error).isEmpty());
        QVERIFY2(error.contains(QStringLiteral("Choose which USB device")), qPrintable(error));
        input.usbNode = QStringLiteral("/dev/bus/usb/001/002");
        QVERIFY(built({QStringLiteral("sound")}, input, &error).isEmpty());
        QVERIFY2(error.contains(QStringLiteral("not asked for")), qPrintable(error));
        for (const QString &bad : {QStringLiteral("/dev/sda"), QStringLiteral("/dev/bus/usb/1/2"), QStringLiteral("/dev/bus/usb/001/002/003"), QStringLiteral("usb")}) {
            input.usbNode = bad;
            QVERIFY2(built({QStringLiteral("usb")}, input, &error).isEmpty(), qPrintable(bad));
            QVERIFY2(error.contains(QStringLiteral("this computer lists")), qPrintable(error));
        }
        // A camera is attached to a VM only as the USB device the probe mapped it to. Chosen without being asked, asked with no
        // choice, or with no USB route (a built-in camera): no request, and the reason names the camera.
        input.usbNode.clear();
        input.videoNode = QStringLiteral("/dev/video0");
        QVERIFY(built({QStringLiteral("sound")}, input, &error).isEmpty());
        QVERIFY2(error.contains(QStringLiteral("not asked for")), qPrintable(error));
        QVERIFY(built({QStringLiteral("camera")}, input, &error).isEmpty());
        QVERIFY2(error.contains(QStringLiteral("not a USB camera")) && error.contains(QStringLiteral("/dev/video0")), qPrintable(error));
        input.videoNode.clear();
        QVERIFY(built({QStringLiteral("camera")}, input, &error).isEmpty());
        QVERIFY2(error.contains(QStringLiteral("Choose which camera")), qPrintable(error));
        input.videoNode = QStringLiteral("/dev/video0");
        input.videoUsbNode = QStringLiteral("/dev/bus/usb/001/005");
        spec = built({QStringLiteral("camera")}, input, &error).value(QStringLiteral("spec")).toObject();
        QVERIFY2(error.isEmpty(), qPrintable(error));
        const QJsonArray expectedCameras{QJsonObject{{QStringLiteral("videoNode"), QStringLiteral("/dev/video0")},
                                                     {QStringLiteral("usbNode"), QStringLiteral("/dev/bus/usb/001/005")}}};
        QCOMPARE(spec.value(QStringLiteral("cameras")).toArray(), expectedCameras);
        // Nothing but the camera was added: no microphone, no sound, no raw USB device.
        QVERIFY(!spec.contains(QStringLiteral("usbDevices")) && !spec.contains(QStringLiteral("microphone")) && !spec.contains(QStringLiteral("pipewireRuntimeDir")));
        // The same USB device chosen as a camera and as a USB device is one grant said twice: refused, not merged.
        input.usbNode = QStringLiteral("/dev/bus/usb/001/005");
        QVERIFY(built({QStringLiteral("camera"), QStringLiteral("usb")}, input, &error).isEmpty());
        QVERIFY2(error.contains(QStringLiteral("same device")), qPrintable(error));
        input.usbNode = QStringLiteral("/dev/bus/usb/001/006");
        spec = built({QStringLiteral("camera"), QStringLiteral("usb")}, input, &error).value(QStringLiteral("spec")).toObject();
        QVERIFY2(error.isEmpty(), qPrintable(error));
        QCOMPARE(spec.value(QStringLiteral("usbDevices")).toArray().size(), 1);
        QCOMPARE(spec.value(QStringLiteral("cameras")).toArray().size(), 1);
        input.usbNode.clear();
        input.videoNode.clear();
        input.videoUsbNode.clear();

        // The last guard, for a plan edited by hand: no request for what the connection or guest cannot carry.
        const QJsonObject vector = deviceVector(QStringLiteral("libvirt-session"), {QStringLiteral("sound")}, all);
        Plan plan = planner.plan(requestFor(vector), capabilitiesFor(vector));
        QVERIFY(plan.ready());
        const auto handEdited = [&](const QStringList &ask, const QString &display, const QString &os) {
            plan.requirements[QStringLiteral("devices")].value = QJsonArray::fromStringList(ask);
            plan.requirements[QStringLiteral("display")].value = display;
            plan.requirements[QStringLiteral("os")].value = os;
            error.clear();
            return planner.createRequest(plan, input, &error).isEmpty();
        };
        // A camera asked for by hand with no choice builds nothing; it is never attached by guessing.
        QVERIFY(handEdited({QStringLiteral("camera")}, QStringLiteral("full-desktop"), QStringLiteral("linux")));
        QVERIFY2(error.contains(QStringLiteral("Choose which camera")), qPrintable(error));
        // A device no provider carries (the plan is edited to ask for one) is still refused by name.
        QVERIFY(handEdited({QStringLiteral("scanner")}, QStringLiteral("full-desktop"), QStringLiteral("linux")));
        QVERIFY2(error.contains(QStringLiteral("libvirt (session)")), qPrintable(error));
        QVERIFY(handEdited({QStringLiteral("gpu")}, QStringLiteral("none"), QStringLiteral("linux")));
        QVERIFY2(error.contains(QStringLiteral("SPICE")), qPrintable(error));
        QVERIFY(handEdited({QStringLiteral("gpu")}, QStringLiteral("full-desktop"), QStringLiteral("windows")));
        QVERIFY2(error.contains(QStringLiteral("Windows")), qPrintable(error));
        input.hostArch = QStringLiteral("AARCH64");
        QVERIFY(handEdited({QStringLiteral("microphone")}, QStringLiteral("full-desktop"), QStringLiteral("linux")));
        QVERIFY2(error.contains(QStringLiteral("x86-64")), qPrintable(error));
        input.hostArch = QStringLiteral("S390X");
        input.usbNode = QStringLiteral("/dev/bus/usb/001/002");
        QVERIFY(handEdited({QStringLiteral("usb")}, QStringLiteral("none"), QStringLiteral("linux")));
        QVERIFY2(error.contains(QStringLiteral("no USB bus")), qPrintable(error));
        input.hostArch = QStringLiteral("X86_64");
        plan.provider = QStringLiteral("libvirt-system");
        // The system connection records through SPICE, so a headless guest has no viewer to record through.
        QVERIFY(handEdited({QStringLiteral("microphone")}, QStringLiteral("none"), QStringLiteral("linux")));
        QVERIFY2(error.contains(QStringLiteral("libvirt (system)")), qPrintable(error));
        QVERIFY(handEdited({QStringLiteral("gpu")}, QStringLiteral("full-desktop"), QStringLiteral("linux")));
        QVERIFY2(error.contains(QStringLiteral("libvirt (system)")), qPrintable(error));
        // USB on the system connection carries the device and routes sound through SPICE, with no PipeWire runtime directory.
        QVERIFY(!handEdited({QStringLiteral("sound"), QStringLiteral("usb")}, QStringLiteral("full-desktop"), QStringLiteral("linux")));
        spec = planner.createRequest(plan, input, &error).value(QStringLiteral("spec")).toObject();
        QVERIFY2(error.isEmpty(), qPrintable(error));
        QCOMPARE(spec.value(QStringLiteral("usbDevices")).toArray().size(), 1);
        QVERIFY(spec.value(QStringLiteral("spiceAudio")).toBool() && !spec.contains(QStringLiteral("pipewireRuntimeDir")) && !spec.contains(QStringLiteral("microphone")));
        // The system microphone is SPICE sound with the duplex codec asked for: spiceAudio and microphone, no PipeWire directory.
        input.usbNode.clear();
        QVERIFY(!handEdited({QStringLiteral("microphone")}, QStringLiteral("full-desktop"), QStringLiteral("linux")));
        spec = planner.createRequest(plan, input, &error).value(QStringLiteral("spec")).toObject();
        QVERIFY2(error.isEmpty(), qPrintable(error));
        QVERIFY(spec.value(QStringLiteral("spiceAudio")).toBool() && spec.value(QStringLiteral("microphone")).toBool() && !spec.contains(QStringLiteral("pipewireRuntimeDir")));
        QCOMPARE(spec.value(QStringLiteral("connection")).toString(), QStringLiteral("SYSTEM"));
    }

    // A container gets a camera or USB node only when asked for and chosen, microphone and sound share the one PipeWire socket,
    // and the plan says so. A stale or unchosen node never reaches the spec.
    void aContainerRequestCarriesTheChosenDevicesAndNothingElse()
    {
        const Planner planner;
        const QJsonObject fixtures = readObject(QStringLiteral(SPEC_FIXTURES));
        QJsonObject vector = vectors().at(0).toObject();
        const auto planFor = [&](const QStringList &ask) {
            QJsonObject v = vector;
            QJsonObject request = v.value(QStringLiteral("request")).toObject();
            QJsonObject answers = request.value(QStringLiteral("answers")).toObject();
            answers.insert(QStringLiteral("devices"), QJsonArray::fromStringList(ask));
            request.insert(QStringLiteral("answers"), answers);
            v.insert(QStringLiteral("request"), request);
            QJsonArray evidence = v.value(QStringLiteral("evidence")).toArray();
            for (const QString &id : {QStringLiteral("VIDEO_DEVICE"), QStringLiteral("USB_DEVICE"), QStringLiteral("PIPEWIRE_SOCKET"), QStringLiteral("DRI_RENDER_NODE")}) evidence.append(id);
            v.insert(QStringLiteral("evidence"), evidence);
            return planner.plan(requestFor(v), capabilitiesFor(v));
        };
        const QStringList everything{QStringLiteral("sound"), QStringLiteral("microphone"), QStringLiteral("camera"), QStringLiteral("gpu"), QStringLiteral("usb")};
        const Plan plan = planFor(everything);
        QVERIFY2(plan.ready(), qPrintable(plan.status));
        QCOMPARE(plan.provider, QStringLiteral("podman-user"));
        QVERIFY(codes(plan.toJson().value(QStringLiteral("warnings")).toArray()).contains(QStringLiteral("PLAN_PIPEWIRE_SOUND_AND_MICROPHONE")));

        CreateInput input;
        input.name = QStringLiteral("box");
        input.videoNode = QStringLiteral("/dev/video0");
        input.usbNode = QStringLiteral("/dev/bus/usb/001/002");
        QString error;
        const QJsonObject spec = planner.createRequest(plan, input, &error).value(QStringLiteral("spec")).toObject();
        QVERIFY2(error.isEmpty(), qPrintable(error));
        QVERIFY(spec.value(QStringLiteral("audio")).toBool());
        QCOMPARE(spec.value(QStringLiteral("gpu")).toString(), QStringLiteral("DRI"));
        QCOMPARE(spec.value(QStringLiteral("devices")).toArray(), (QJsonArray{QStringLiteral("/dev/video0"), QStringLiteral("/dev/bus/usb/001/002")}));
        const QJsonObject shape = fixtures.value(QStringLiteral("containerPlan")).toObject().value(QStringLiteral("camera-usb-microphone-gpu")).toObject();
        QCOMPARE(QStringList(spec.keys()), QStringList(shape.keys()));

        // A microphone alone is the same socket; no device nodes are added for it.
        const Plan micOnly = planFor({QStringLiteral("microphone")});
        QVERIFY(micOnly.ready());
        CreateInput bare;
        bare.name = QStringLiteral("box");
        const QJsonObject micSpec = planner.createRequest(micOnly, bare, &error).value(QStringLiteral("spec")).toObject();
        QVERIFY2(error.isEmpty(), qPrintable(error));
        QVERIFY(micSpec.value(QStringLiteral("audio")).toBool() && !micSpec.contains(QStringLiteral("devices")));

        // Asked for and not chosen, chosen and not asked for, and look-alike nodes: no request, never a guess.
        CreateInput unchosen = bare;
        unchosen.usbNode = QStringLiteral("/dev/bus/usb/001/002");
        QVERIFY(planner.createRequest(plan, unchosen, &error).isEmpty());
        QVERIFY2(error.contains(QStringLiteral("Choose which camera")), qPrintable(error));
        unchosen = bare;
        unchosen.videoNode = QStringLiteral("/dev/video0");
        QVERIFY(planner.createRequest(plan, unchosen, &error).isEmpty());
        QVERIFY2(error.contains(QStringLiteral("Choose which USB device")), qPrintable(error));
        QVERIFY(planner.createRequest(micOnly, unchosen, &error).isEmpty());
        QVERIFY2(error.contains(QStringLiteral("not asked for")), qPrintable(error));
        for (const QString &bad : {QStringLiteral("/dev/video"), QStringLiteral("/dev/video0x"), QStringLiteral("/dev/null"), QStringLiteral("/dev/video0/../sda")}) {
            CreateInput lookAlike = input;
            lookAlike.videoNode = bad;
            QVERIFY2(planner.createRequest(plan, lookAlike, &error).isEmpty(), qPrintable(bad));
            QVERIFY2(error.contains(QStringLiteral("this computer lists")), qPrintable(error));
        }
        // Without the host's evidence the plan is not ready, so no request can be made for it.
        QJsonObject noCamera = vector;
        QJsonObject request = noCamera.value(QStringLiteral("request")).toObject();
        QJsonObject answers = request.value(QStringLiteral("answers")).toObject();
        answers.insert(QStringLiteral("devices"), QJsonArray{QStringLiteral("camera")});
        request.insert(QStringLiteral("answers"), answers);
        noCamera.insert(QStringLiteral("request"), request);
        const Plan blocked = planner.plan(requestFor(noCamera), capabilitiesFor(noCamera));
        QVERIFY(!blocked.ready() || blocked.provider != QLatin1String("podman-user"));
    }

    // A plan edited by hand to carry a device no libvirt route exists for builds no request, never one that drops it. A camera
    // is carried (as a USB device), but a plan that asks for one without the probe's USB mapping builds nothing either.
    void createRequestNeverDropsAVmDevice()
    {
        const Planner planner;
        const QJsonObject vector = systemVector(QStringLiteral("none"), {}, false);
        Plan plan = planner.plan(requestFor(vector), capabilitiesFor(vector));
        QVERIFY2(plan.ready(), qPrintable(plan.status));
        QCOMPARE(plan.provider, QStringLiteral("libvirt-session"));
        CreateInput input;
        input.name = QStringLiteral("whole-os");
        input.diskPath = QStringLiteral("/home/u/whole-os.qcow2");
        input.runtimeDir = QStringLiteral("/run/user/1000");
        for (const QString &device : {QStringLiteral("scanner")}) {
            plan.requirements[QStringLiteral("devices")].value = QJsonArray{QStringLiteral("sound"), device};
            QString error;
            QVERIFY2(planner.createRequest(plan, input, &error).isEmpty(), qPrintable(device));
            QVERIFY2(error.contains(QStringLiteral("libvirt (session)")), qPrintable(error));
        }
        plan.requirements[QStringLiteral("devices")].value = QJsonArray{QStringLiteral("camera"), QStringLiteral("sound")};
        QString error;
        QVERIFY(planner.createRequest(plan, input, &error).isEmpty());
        QVERIFY2(error.contains(QStringLiteral("Choose which camera")), qPrintable(error));
        input.videoNode = QStringLiteral("/dev/video0");
        error.clear();
        QVERIFY(planner.createRequest(plan, input, &error).isEmpty());
        QVERIFY2(error.contains(QStringLiteral("not a USB camera")), qPrintable(error));
        input.videoNode.clear();
        plan.requirements[QStringLiteral("devices")].value = QJsonArray{QStringLiteral("sound")};
        error.clear();
        QVERIFY2(!planner.createRequest(plan, input, &error).isEmpty(), qPrintable(error));
    }

    // The last guard: a plan edited by hand to ask the system connection for what it refuses builds no request, with the same
    // reason. A session plan keeps what it always did, and a system plan without those answers names its connection.
    void createRequestNeverBuildsWhatTheSystemConnectionRefuses()
    {
        const Planner planner;
        const QJsonObject vector = systemVector(QStringLiteral("none"), {}, true);
        Plan plan = planner.plan(requestFor(vector), capabilitiesFor(vector));
        QVERIFY2(plan.ready(), qPrintable(plan.status));
        CreateInput input;
        input.name = QStringLiteral("whole-os");
        input.diskPath = QStringLiteral("/var/lib/libvirt/images/whole-os.qcow2");
        input.runtimeDir = QStringLiteral("/run/user/1000");
        input.folders.append({QStringLiteral("/srv/data"), false});
        QString error;
        QCOMPARE(planner.createRequest(plan, input, &error).value(QStringLiteral("spec")).toObject().value(QStringLiteral("connection")).toString(), QStringLiteral("SYSTEM"));

        for (const QString &files : {QStringLiteral("home"), QStringLiteral("home-read"), QStringLiteral("chosen-read"), QStringLiteral("chosen-write")}) {
            plan.requirements[QStringLiteral("files")].value = files;
            error.clear();
            const QJsonObject result = planner.createRequest(plan, input, &error).value(QStringLiteral("spec")).toObject();
            QVERIFY2(error.isEmpty(), qPrintable(error));
            QCOMPARE(result.value(QStringLiteral("connection")).toString(), QStringLiteral("SYSTEM"));
            if (files.startsWith(QLatin1String("home")))
                QCOMPARE(result.value(QStringLiteral("home")).toString(), files == QLatin1String("home") ? QStringLiteral("READ_WRITE") : QStringLiteral("READ_ONLY"));
            else {
                QCOMPARE(result.value(QStringLiteral("shares")).toArray().size(), 1);
                QCOMPARE(result.value(QStringLiteral("shares")).toArray().at(0).toObject().value(QStringLiteral("readOnly")).toBool(), files == QLatin1String("chosen-read"));
            }
        }
        plan.requirements[QStringLiteral("files")].value = QStringLiteral("none");
        plan.requirements[QStringLiteral("display")].value = QStringLiteral("none");
        plan.requirements[QStringLiteral("devices")].value = QJsonArray{QStringLiteral("sound")};
        error.clear();
        QVERIFY(planner.createRequest(plan, input, &error).isEmpty());
        QVERIFY2(error.contains(QStringLiteral("SPICE")), qPrintable(error));
        plan.requirements[QStringLiteral("display")].value = QStringLiteral("full-desktop");
        error.clear();
        const QJsonObject systemSound = planner.createRequest(plan, input, &error).value(QStringLiteral("spec")).toObject();
        QVERIFY2(error.isEmpty(), qPrintable(error));
        QVERIFY(systemSound.value(QStringLiteral("spiceAudio")).toBool());

        // A session VM still carries no connection key, and a whole home is still an access level.
        plan.provider = QStringLiteral("libvirt-session");
        plan.requirements[QStringLiteral("files")].value = QStringLiteral("home");
        error.clear();
        QJsonObject spec = planner.createRequest(plan, input, &error).value(QStringLiteral("spec")).toObject();
        QVERIFY2(error.isEmpty(), qPrintable(error));
        QVERIFY(!spec.contains(QStringLiteral("connection")));
        QCOMPARE(spec.value(QStringLiteral("home")).toString(), QStringLiteral("READ_WRITE"));
        QCOMPARE(spec.value(QStringLiteral("pipewireRuntimeDir")).toString(), QStringLiteral("/run/user/1000"));

        // A session VM that asks for sound but has no runtime folder is refused too, never created without sound.
        input.runtimeDir.clear();
        error.clear();
        QVERIFY(planner.createRequest(plan, input, &error).isEmpty());
        QVERIFY2(error.contains(QStringLiteral("XDG_RUNTIME_DIR")), qPrintable(error));

        // Chosen folders keep their own access on the session connection.
        input.runtimeDir = QStringLiteral("/run/user/1000");
        plan.requirements[QStringLiteral("files")].value = QStringLiteral("chosen-write");
        spec = planner.createRequest(plan, input, &error).value(QStringLiteral("spec")).toObject();
        QCOMPARE(spec.value(QStringLiteral("shares")).toArray().size(), 1);
        QCOMPARE(spec.value(QStringLiteral("shares")).toArray().at(0).toObject().value(QStringLiteral("readOnly")).toBool(), false);
    }

    void panelsFollowTheProvidersCapabilities()
    {
        const Planner planner;
        auto ids = [](const QList<PanelState> &list, bool available) {
            QStringList out;
            for (const PanelState &s : list) if (s.available == available) out.append(s.panel.id);
            return out;
        };
        const QList<PanelState> podmanSimple = planner.panels(QStringLiteral("podman-user"), UiMode::Simple);
        QCOMPARE(ids(podmanSimple, true), QStringList({QStringLiteral("overview"), QStringLiteral("general"), QStringLiteral("applications"), QStringLiteral("activity"), QStringLiteral("isolation")}));
        QCOMPARE(ids(podmanSimple, false), QStringList({QStringLiteral("devices")}));
        const QList<PanelState> vmAdvanced = planner.panels(QStringLiteral("libvirt-session"), UiMode::Advanced);
        QVERIFY(ids(vmAdvanced, true).contains(QStringLiteral("boot")));
        QVERIFY(ids(vmAdvanced, true).contains(QStringLiteral("snapshots")));
        QVERIFY(ids(vmAdvanced, false).contains(QStringLiteral("passthrough")));
        QVERIFY(ids(vmAdvanced, true).contains(QStringLiteral("details")));
        QVERIFY(!ids(podmanSimple, true).contains(QStringLiteral("details")));
        for (const PanelState &s : vmAdvanced) QCOMPARE(s.available, s.missing.isEmpty());
        QVERIFY(ids(planner.panels(QStringLiteral("distrobox"), UiMode::Intermediate), false).contains(QStringLiteral("resources")));
    }

    void namesFollowTheServicesRule()
    {
        const Planner planner;
        QVERIFY(planner.validName(QStringLiteral("dev")));
        QVERIFY(planner.validName(QStringLiteral("Fedora-44.box_2")));
        QVERIFY(!planner.validName(QString()));
        QVERIFY(!planner.validName(QStringLiteral("-dev")));
        QVERIFY(!planner.validName(QStringLiteral("a b")));
        QVERIFY(!planner.validName(QString(65, QLatin1Char('a'))));
    }

    void theHostIsRead()
    {
        const HostResources host = HostResources::detect(QDir::tempPath());
        QVERIFY(host.threads >= 1);
        QVERIFY(host.memoryMiB > 0);
        QVERIFY(host.known());
    }
};

QTEST_GUILESS_MAIN(PlanTest)
#include "tst_plan.moc"
