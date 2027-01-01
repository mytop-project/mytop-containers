#include "FakeDaemon.h"

#include <QJsonDocument>
#include <QLocalSocket>
#include <QtEndian>

namespace
{
const QString PodmanInstance = QString(64, QLatin1Char('a'));
const QString IntegratedInstance = QString(64, QLatin1Char('b'));
const QString VmInstance = QStringLiteral("11111111-2222-3333-4444-555555555555");
}

FakeDaemon::FakeDaemon(QObject *parent)
    : QObject(parent)
{
    m_workloads = {
        workload(QStringLiteral("web"), QStringLiteral("Web"), QStringLiteral("ROOTLESS_PODMAN"), PodmanInstance, QStringLiteral("running")),
        workload(QStringLiteral("dev"), QStringLiteral("Dev"), QStringLiteral("INTEGRATED_CONTAINER"), IntegratedInstance, QStringLiteral("exited"), true),
        workload(QStringLiteral("win"), QStringLiteral("Windows"), QStringLiteral("LIBVIRT_QEMU_SESSION"), VmInstance, QStringLiteral("running")),
    };
    QLocalServer::removeServer(socketPath());
    m_server.listen(socketPath());
    connect(&m_server, &QLocalServer::newConnection, this, [this]() {
        while (QLocalSocket *socket = m_server.nextPendingConnection()) {
            connect(socket, &QLocalSocket::readyRead, socket, [this, socket]() {
                // Framed mode (the real daemon's protocol 3): `\0RV3`, then frames of a big-endian length and id and the
                // body. Its replies are protocol 2's, so a framed body is handled as the same words declared @proto=2.
                QByteArray data = socket->property("pending").toByteArray() + socket->readAll();
                if (data.startsWith(QByteArray("\0RV3", 4))) {
                    socket->setProperty("framed", true);
                    if (data.size() < 12) {
                        socket->setProperty("pending", data);
                        return;
                    }
                    const quint32 length = qFromBigEndian<quint32>(data.constData() + 4);
                    if (data.size() < qsizetype(12 + length)) {
                        socket->setProperty("pending", data);
                        return;
                    }
                    socket->setProperty("pending", QByteArray());
                    const QString body = QString::fromUtf8(data.mid(12, qsizetype(length)));
                    if (!framedRefusal.isEmpty() && !body.startsWith(QStringLiteral("desktop-")) && !body.startsWith(QStringLiteral("compartment-statuses"))
                        && !body.startsWith(QStringLiteral("hello")) && !body.startsWith(QStringLiteral("host-")) && !body.startsWith(QStringLiteral("providers"))
                        && !body.startsWith(QStringLiteral("libvirt-")) && !body.startsWith(QStringLiteral("reload-inventory"))) {
                        requests.append(QStringLiteral("@proto=2 ") + body);
                        send(socket, QJsonObject{{QStringLiteral("error"), QJsonObject{{QStringLiteral("code"), framedRefusal}, {QStringLiteral("reason"), QStringLiteral("refused")}}}});
                        return;
                    }
                    handle(socket, QStringLiteral("@proto=2 ") + body);
                    return;
                }
                const int newline = data.indexOf('\n');
                if (newline >= 0) {
                    handle(socket, QString::fromUtf8(data.left(newline)));
                } else {
                    socket->setProperty("pending", data);
                }
            });
            connect(socket, &QLocalSocket::disconnected, socket, &QObject::deleteLater);
        }
    });
}

QString FakeDaemon::socketPath() const
{
    return m_dir.path() + QStringLiteral("/agent.sock");
}

QJsonArray FakeDaemon::actionsFor(const QString &state, const QString &kind) const
{
    QJsonArray actions = baseActionsFor(state);
    if (kind == QLatin1String("LIBVIRT_QEMU_SESSION") && (state == QLatin1String("running") || state == QLatin1String("paused") || state == QLatin1String("shutting-down"))) {
        actions.append(QStringLiteral("FORCE_STOP"));
    }
    return actions;
}

QJsonArray FakeDaemon::baseActionsFor(const QString &state) const
{
    if (state == QLatin1String("running")) {
        return {QStringLiteral("STOP"), QStringLiteral("PAUSE")};
    }
    if (state == QLatin1String("paused")) {
        return {QStringLiteral("RESUME")};
    }
    if (state == QLatin1String("exited") || state == QLatin1String("shutoff")) {
        return {QStringLiteral("START")};
    }
    return {};
}

QJsonObject FakeDaemon::workload(const QString &id, const QString &name, const QString &kind, const QString &instance, const QString &state, bool exportable) const
{
    const bool vmRunning = kind == QLatin1String("LIBVIRT_QEMU_SESSION") && state == QLatin1String("running");
    return {
        {QStringLiteral("id"), id},
        {QStringLiteral("name"), name},
        {QStringLiteral("kind"), kind},
        {QStringLiteral("instanceId"), instance},
        {QStringLiteral("group"), QJsonValue::Null},
        {QStringLiteral("state"), state.isEmpty() ? QJsonValue::Null : QJsonValue(state)},
        {QStringLiteral("actions"), actionsFor(state, kind)},
        {QStringLiteral("display"), vmRunning},
        {QStringLiteral("console"), vmRunning},
        {QStringLiteral("exportable"), exportable},
    };
}

void FakeDaemon::addEvent(const QString &id, const QString &name, const QString &kind, const QString &from, const QString &to, const QString &message)
{
    m_events.append(QJsonObject{
        {QStringLiteral("seq"), ++m_seq},
        {QStringLiteral("id"), id},
        {QStringLiteral("name"), name},
        {QStringLiteral("kind"), kind},
        {QStringLiteral("from"), from.isEmpty() ? QJsonValue::Null : QJsonValue(from)},
        {QStringLiteral("to"), to.isEmpty() ? QJsonValue::Null : QJsonValue(to)},
        {QStringLiteral("message"), message.isEmpty() ? QJsonValue::Null : QJsonValue(message)},
    });
}

void FakeDaemon::enroll(const QString &id, const QString &instanceId)
{
    enrolled.append(QJsonObject{{QStringLiteral("id"), id}, {QStringLiteral("runtime"), QJsonObject{{QStringLiteral("instanceId"), instanceId}}}});
}

void FakeDaemon::addWorkload(const QJsonObject &workload)
{
    m_workloads.append(workload);
}

void FakeDaemon::setState(const QString &id, const QString &state)
{
    for (int i = 0; i < m_workloads.size(); ++i) {
        QJsonObject item = m_workloads.at(i).toObject();
        if (item.value(QStringLiteral("id")).toString() != id) {
            continue;
        }
        const QString from = item.value(QStringLiteral("state")).toString();
        const bool vmRunning = item.value(QStringLiteral("kind")).toString() == QLatin1String("LIBVIRT_QEMU_SESSION") && state == QLatin1String("running");
        item.insert(QStringLiteral("state"), state);
        item.insert(QStringLiteral("actions"), actionsFor(state, item.value(QStringLiteral("kind")).toString()));
        item.insert(QStringLiteral("display"), vmRunning);
        item.insert(QStringLiteral("console"), vmRunning);
        m_workloads.replace(i, item);
        addEvent(id, item.value(QStringLiteral("name")).toString(), QStringLiteral("STATE_CHANGED"), from, state, QString());
    }
}

void FakeDaemon::removeWorkload(const QString &id)
{
    for (int i = 0; i < m_workloads.size(); ++i) {
        if (m_workloads.at(i).toObject().value(QStringLiteral("id")).toString() == id) {
            m_workloads.removeAt(i);
            return;
        }
    }
}

void FakeDaemon::replaceInstance(const QString &id, const QString &instanceId)
{
    for (int i = 0; i < m_workloads.size(); ++i) {
        QJsonObject item = m_workloads.at(i).toObject();
        if (item.value(QStringLiteral("id")).toString() == id) {
            item.insert(QStringLiteral("instanceId"), instanceId);
            m_workloads.replace(i, item);
        }
    }
}

void FakeDaemon::handle(QLocalSocket *socket, const QString &line)
{
    requests.append(line);
    if (!answering) {
        socket->disconnectFromServer();
        return;
    }
    const QStringList words = line.split(QLatin1Char(' '), Qt::SkipEmptyParts);
    QJsonObject reply;
    if (words.size() < 2 || words.at(0) != QLatin1String("@proto=2")) {
        reply = {{QStringLiteral("type"), QStringLiteral("invalid")}, {QStringLiteral("reason"), QStringLiteral("Malformed client declaration")}};
    } else if (verbReplies.contains(words.at(1))) {
        reply = verbReplies.value(words.at(1));
    } else if (words.at(1) == QLatin1String("desktop-snapshot")) {
        const bool hasCursor = words.size() > 2;
        const qint64 since = hasCursor ? words.at(2).toLongLong() : 0;
        QJsonArray events;
        if (hasCursor) {
            for (const QJsonValue &value : std::as_const(m_events)) {
                if (value.toObject().value(QStringLiteral("seq")).toInteger() > since) {
                    events.append(value);
                }
            }
        }
        reply = {{QStringLiteral("cursor"), m_seq}, {QStringLiteral("reset"), false}, {QStringLiteral("workloads"), m_workloads}, {QStringLiteral("events"), events}};
    } else if (words.at(1) == "compartment-distrobox" && words.size() == 5 && words.at(3) == IntegratedInstance && words.at(4) == "check") {
        reply = {{"type", "completed"}, {"operation", "check"}};
    } else if (words.at(1) == QLatin1String("compartment-enter") && enterSupported && words.size() == 4) {
        QJsonObject found;
        for (const QJsonValue &value : std::as_const(m_workloads)) {
            if (value.toObject().value(QStringLiteral("id")).toString() == words.at(2)) found = value.toObject();
        }
        const QString kind = found.value(QStringLiteral("kind")).toString();
        const auto argv = [](const QStringList &items) { QJsonArray list; for (const QString &item : items) list.append(item); return list; };
        if (found.isEmpty()) {
            reply = {{QStringLiteral("type"), QStringLiteral("unavailable")}, {QStringLiteral("reason"), QStringLiteral("No such environment.")}};
        } else if (kind == QLatin1String("LIBVIRT_QEMU_SESSION")) {
            reply = {{QStringLiteral("type"), QStringLiteral("unavailable")}, {QStringLiteral("reason"), QStringLiteral("A VM has a console and a display instead.")}};
        } else if (kind == QLatin1String("INTEGRATED_CONTAINER")) {
            reply = {{QStringLiteral("type"), QStringLiteral("command")}, {QStringLiteral("via"), QStringLiteral("distrobox")},
                     {QStringLiteral("argv"), argv({QStringLiteral("distrobox"), QStringLiteral("enter"), QStringLiteral("--name"), found.value(QStringLiteral("name")).toString()})}};
        } else if (found.value(QStringLiteral("state")).toString() != QLatin1String("running")) {
            reply = {{QStringLiteral("type"), QStringLiteral("unavailable")}, {QStringLiteral("reason"), QStringLiteral("It is not running. Start it to open a terminal.")}};
        } else {
            reply = {{QStringLiteral("type"), QStringLiteral("command")}, {QStringLiteral("via"), QStringLiteral("podman")},
                     {QStringLiteral("argv"), argv({QStringLiteral("podman"), QStringLiteral("exec"), QStringLiteral("-it"), QStringLiteral("--"), words.at(3),
                                                    QStringLiteral("sh"), QStringLiteral("-c"), QStringLiteral("exec bash -l 2>/dev/null || exec sh -l")})}};
        }
    } else if (words.at(1) == QLatin1String("providers") && providersSupported) {
        const auto record = [](const QString &id, const QString &name, const QString &family, const QString &status, const QString &isolation, int count,
                               const QStringList &caps, const QStringList &evidence, const QString &reason, const QString &setup) {
            QJsonObject r{{QStringLiteral("id"), id}, {QStringLiteral("name"), name}, {QStringLiteral("family"), family}, {QStringLiteral("status"), status},
                          {QStringLiteral("isolation"), isolation}, {QStringLiteral("environments"), count},
                          {QStringLiteral("capabilities"), QJsonArray::fromStringList(caps)}, {QStringLiteral("evidence"), QJsonArray::fromStringList(evidence)}};
            if (!reason.isEmpty()) r.insert(QStringLiteral("reason"), reason);
            if (!setup.isEmpty()) r.insert(QStringLiteral("setup"), setup);
            return r;
        };
        reply = {{QStringLiteral("type"), QStringLiteral("report")}, {QStringLiteral("providers"), QJsonArray{
            distroboxStatus == QLatin1String("AVAILABLE")
                ? record(QStringLiteral("distrobox"), QStringLiteral("Distrobox"), QStringLiteral("CONTAINER"), distroboxStatus, QStringLiteral("Integrated"), 1,
                         {QStringLiteral("Create")}, {QStringLiteral("Found /usr/bin/distrobox")}, QString(), QString())
                : record(QStringLiteral("distrobox"), QStringLiteral("Distrobox"), QStringLiteral("CONTAINER"), distroboxStatus, QStringLiteral("Integrated"), 0,
                         {}, {QStringLiteral("No distrobox program in /usr/bin/distrobox")}, QStringLiteral("Distrobox is not installed."), QStringLiteral("sudo dnf install distrobox")),
            record(QStringLiteral("libvirt-session"), QStringLiteral("libvirt (session)"), QStringLiteral("VM"), QStringLiteral("AVAILABLE"), QStringLiteral("Separate computer"), 1,
                   {QStringLiteral("Create"), QStringLiteral("Snapshots")}, {QStringLiteral("session socket exists")}, QString(), QString()),
            systemStatus == QLatin1String("AVAILABLE")
                ? record(QStringLiteral("libvirt-system"), QStringLiteral("libvirt (system)"), QStringLiteral("VM"), systemStatus, QStringLiteral("Separate computer"), 1,
                         {QStringLiteral("Create")}, {QStringLiteral("system socket answers")}, QString(), QString())
                : record(QStringLiteral("libvirt-system"), QStringLiteral("libvirt (system)"), QStringLiteral("VM"), systemStatus, QStringLiteral("Separate computer"), 0,
                         {}, {}, systemDenied, QString()),
            record(QStringLiteral("podman-user"), QStringLiteral("Podman (you)"), QStringLiteral("CONTAINER"), QStringLiteral("AVAILABLE"), QStringLiteral("Contained"), 1,
                   {QStringLiteral("Create"), QStringLiteral("Terminal")}, {QStringLiteral("podman version: 5.6.1")}, QString(), QString()),
        }}};
    } else if (words.at(1) == QLatin1String("host-capabilities")) {
        QJsonArray evidence;
        auto add = [&](const QString &capability, bool available, const QString &detail) {
            evidence.append(QJsonObject{{QStringLiteral("capability"), capability}, {QStringLiteral("status"), available ? QStringLiteral("AVAILABLE") : QStringLiteral("UNAVAILABLE")},
                                        {QStringLiteral("basis"), QStringLiteral("OBSERVED")}, {QStringLiteral("detail"), detail}});
        };
        add(QStringLiteral("KVM_DEVICE"), kvmAvailable, kvmAvailable ? QStringLiteral("/dev/kvm opens read-write") : QStringLiteral("/dev/kvm does not exist"));
        add(QStringLiteral("QEMU_SYSTEM"), true, QStringLiteral("qemu-system-x86_64 found"));
        add(QStringLiteral("LIBVIRT_SESSION"), true, QStringLiteral("session socket exists"));
        add(QStringLiteral("OVMF_UEFI"), true, QStringLiteral("OVMF found"));
        add(QStringLiteral("OVMF_SECURE_BOOT"), false, QStringLiteral("no secure boot firmware descriptor"));
        add(QStringLiteral("SWTPM"), true, QStringLiteral("swtpm found"));
        add(QStringLiteral("SPICE"), true, QStringLiteral("spice module found"));
        add(QStringLiteral("VNC"), true, QStringLiteral("built in"));
        add(QStringLiteral("VIRTIOFS"), virtiofsAvailable, virtiofsAvailable ? QStringLiteral("virtiofsd found") : QStringLiteral("virtiofsd not installed"));
        add(QStringLiteral("VIRTIOFS_TRANSLATE_IDS"), virtiofsAvailable, QStringLiteral("virtiofsd ID translation"));
        add(QStringLiteral("VIRTIOFS_READONLY"), virtiofsAvailable, QStringLiteral("virtiofsd read-only"));
        add(QStringLiteral("QEMU_BRIDGE_HELPER"), bridgeHelperAvailable, bridgeHelperAvailable ? QStringLiteral("virbr0 is allowed") : QStringLiteral("qemu-bridge-helper is not installed"));
        if (!videoNodes.isEmpty()) add(QStringLiteral("VIDEO_DEVICE"), true, QStringLiteral("%1 accessible video nodes").arg(videoNodes.size()));
        if (!usbNodes.isEmpty()) add(QStringLiteral("USB_DEVICE"), true, QStringLiteral("%1 accessible USB device nodes").arg(usbNodes.size()));
        QJsonArray tools;
        for (const QString &id : {QStringLiteral("QEMU_IMG"), QStringLiteral("LIBVIRT_PYTHON"), QStringLiteral("SPICE_VIEWER"),
                                  QStringLiteral("VNC_VIEWER"), QStringLiteral("ROOTLESS_NETWORK"), QStringLiteral("WAYLAND_SOCKET")}) {
            tools.append(QJsonObject{{QStringLiteral("id"), id}, {QStringLiteral("status"), missingStackTools.contains(id) ? QStringLiteral("UNAVAILABLE") : QStringLiteral("AVAILABLE")},
                                     {QStringLiteral("detail"), id + (missingStackTools.contains(id) ? QStringLiteral(" missing") : QStringLiteral(" available"))}});
        }
        reply = {{QStringLiteral("type"), QStringLiteral("report")}, {QStringLiteral("report"), QJsonObject{{QStringLiteral("evidence"), evidence},
                                        {QStringLiteral("tools"), tools}, {QStringLiteral("distribution"), QJsonObject{{QStringLiteral("id"), distributionId}, {QStringLiteral("imageBased"), imageBased}}},
                                        {QStringLiteral("bridges"), QJsonArray{QStringLiteral("virbr0")}},
                                                                                                          {QStringLiteral("videoNodes"), QJsonArray::fromStringList(videoNodes)},
                                                                                                          {QStringLiteral("usbNodes"), QJsonArray::fromStringList(usbNodes)},
                                                                                                          {QStringLiteral("cameras"), cameras}}}};
    } else if (words.at(1) == QLatin1String("libvirt-capabilities-system") && systemStatus != QLatin1String("AVAILABLE")) {
        reply = {{QStringLiteral("type"), QStringLiteral("failed")}, {QStringLiteral("reason"), systemDenied}};
    } else if (words.at(1) == QLatin1String("libvirt-capabilities") || words.at(1) == QLatin1String("libvirt-capabilities-system")) {
        const bool system = words.at(1) == QLatin1String("libvirt-capabilities-system");
        auto strings = [](const QStringList &items) { QJsonArray list; for (const QString &item : items) list.append(item); return list; };
        auto guest = [&](const QString &arch, bool kvm, bool tcg, const QStringList &machines, const QStringList &loaders, const QStringList &graphics,
                         const QStringList &video, const QStringList &buses, const QStringList &tpm) {
            QJsonObject object{{QStringLiteral("arch"), arch}, {QStringLiteral("emulator"), QStringLiteral("/usr/bin/qemu-system-") + arch}, {QStringLiteral("machines"), strings(machines)},
                               {QStringLiteral("defaultMachine"), machines.first()}, {QStringLiteral("kvm"), kvm}, {QStringLiteral("tcg"), tcg},
                               {QStringLiteral("domainCapabilitiesKnown"), domainCapabilitiesKnown}};
            if (domainCapabilitiesKnown) {
                object.insert(QStringLiteral("firmwareLoaders"), strings(loaders));
                object.insert(QStringLiteral("graphics"), strings(graphics));
                object.insert(QStringLiteral("video"), strings(video));
                object.insert(QStringLiteral("diskBuses"), strings(buses));
                object.insert(QStringLiteral("tpmModels"), strings(tpm));
                object.insert(QStringLiteral("filesystemDrivers"), strings({QStringLiteral("virtiofs")}));
            }
            return object;
        };
        reply = {{QStringLiteral("type"), QStringLiteral("report")}, {QStringLiteral("report"), QJsonObject{
            {QStringLiteral("connection"), system ? QStringLiteral("SYSTEM") : QStringLiteral("SESSION")}, {QStringLiteral("hostArch"), QStringLiteral("x86_64")}, {QStringLiteral("libvirtVersion"), 11000000},
            {QStringLiteral("guests"), QJsonArray{
                guest(QStringLiteral("x86_64"), kvmAvailable, true, {QStringLiteral("q35"), QStringLiteral("pc")},
                      x86HasUefi ? QStringList{QStringLiteral("/usr/share/OVMF/OVMF_CODE.fd")} : QStringList(), {QStringLiteral("spice"), QStringLiteral("vnc")},
                      {QStringLiteral("virtio"), QStringLiteral("qxl"), QStringLiteral("vga")}, {QStringLiteral("virtio"), QStringLiteral("sata"), QStringLiteral("usb")},
                      x86HasTpm ? QStringList{QStringLiteral("tpm-crb"), QStringLiteral("tpm-tis")} : QStringList()),
                guest(QStringLiteral("aarch64"), false, true, {QStringLiteral("virt")}, {QStringLiteral("/usr/share/AAVMF/AAVMF_CODE.fd")},
                      arm64HasSpice ? QStringList{QStringLiteral("spice"), QStringLiteral("vnc")} : QStringList{QStringLiteral("vnc")},
                      {QStringLiteral("virtio")}, {QStringLiteral("virtio"), QStringLiteral("usb")}, {})}}}}};
    } else if (words.at(1) == QLatin1String("compartment-force-stop") && words.size() == 5 && !forceStopFails.isEmpty()) {
        reply = {{QStringLiteral("type"), QStringLiteral("failed")}, {QStringLiteral("reason"), forceStopFails}};
    } else if (words.at(1) == QLatin1String("compartment-force-stop") && words.size() == 5) {
        setState(words.at(2), QStringLiteral("shutoff"));
        reply = {{QStringLiteral("type"), QStringLiteral("completed")}, {QStringLiteral("operation"), QStringLiteral("force-stop")}, {QStringLiteral("containerId"), words.at(3)}, {QStringLiteral("state"), QJsonValue::Null}};
    } else if (words.size() == 4 && QStringList{QStringLiteral("compartment-start"), QStringLiteral("compartment-stop"),
                                                 QStringLiteral("compartment-pause"), QStringLiteral("compartment-resume")}.contains(words.at(1))) {
        const QString verb = words.at(1).mid(int(sizeof("compartment-")) - 1);
        const QString id = words.at(2);
        if (id == stuckId) {
            // Accepts the request and reports success, but nothing changed.
            const QString current = [&] {
                for (const QJsonValue &value : std::as_const(m_workloads)) {
                    if (value.toObject().value(QStringLiteral("id")).toString() == id) {
                        return value.toObject().value(QStringLiteral("state")).toString();
                    }
                }
                return QString();
            }();
            reply = {{QStringLiteral("type"), QStringLiteral("completed")}, {QStringLiteral("operation"), verb}, {QStringLiteral("containerId"), words.at(3)}, {QStringLiteral("state"), current}};
        } else if (id == failingId) {
            addEvent(id, id, QStringLiteral("OPERATION_FAILED"), QString(), QString(), QStringLiteral("podman: boom"));
            reply = {{QStringLiteral("type"), QStringLiteral("failed")}, {QStringLiteral("reason"), QStringLiteral("podman: boom")}};
        } else {
            const bool vm = id == QLatin1String("win");
            if (vm && verb == QLatin1String("stop") && !vmStopFails.isEmpty()) {
                send(socket, QJsonObject{{QStringLiteral("type"), QStringLiteral("failed")}, {QStringLiteral("reason"), vmStopFails}});
                socket->flush();
                return;
            } else if (vm && verb == QLatin1String("stop")) {
                // Like the real daemon: the provider accepted the request; the state is not reported.
                if (vmStopBehavior == QLatin1String("shutoff")) {
                    setState(id, QStringLiteral("shutoff"));
                }
                send(socket, QJsonObject{{QStringLiteral("type"), QStringLiteral("completed")}, {QStringLiteral("operation"), verb}, {QStringLiteral("containerId"), words.at(3)}, {QStringLiteral("state"), QJsonValue::Null}});
                socket->flush();
                return;
            }
            const QString next = verb == QLatin1String("start") || verb == QLatin1String("resume") ? QStringLiteral("running")
                : verb == QLatin1String("pause")                                                  ? QStringLiteral("paused")
                                                                                                  : QStringLiteral("exited");
            setState(id, next);
            reply = {{QStringLiteral("type"), QStringLiteral("completed")}, {QStringLiteral("operation"), verb}, {QStringLiteral("containerId"), words.at(3)}, {QStringLiteral("state"), next}};
        }
    } else if (words.at(1) == QLatin1String("compartment-vm-config") && words.size() == 4) {
        if (words.at(2) == QLatin1String("win") && words.at(3) == VmInstance && !vmConfigUnavailable) {
            reply = {{QStringLiteral("type"), QStringLiteral("report")}, {QStringLiteral("compartmentId"), words.at(2)},
                     {QStringLiteral("instanceId"), vmConfigInstanceOverride.isEmpty() ? VmInstance : vmConfigInstanceOverride},
                     {QStringLiteral("vcpus"), 4}, {QStringLiteral("maxVcpus"), 8},
                     {QStringLiteral("memoryBytes"), 8589934592.0}, {QStringLiteral("maxMemoryBytes"), 17179869184.0},
                     {QStringLiteral("disks"), QJsonArray{
                         QJsonObject{{QStringLiteral("target"), QStringLiteral("vda")}, {QStringLiteral("device"), QStringLiteral("disk")},
                             {QStringLiteral("bus"), QStringLiteral("virtio")}, {QStringLiteral("format"), QStringLiteral("qcow2")}, {QStringLiteral("readOnly"), false}},
                         QJsonObject{{QStringLiteral("target"), QStringLiteral("sda")}, {QStringLiteral("device"), QStringLiteral("cdrom")},
                             {QStringLiteral("bus"), QStringLiteral("sata")}, {QStringLiteral("format"), QStringLiteral("raw")}, {QStringLiteral("readOnly"), true}}}},
                     {QStringLiteral("interfaces"), QJsonArray{
                         QJsonObject{{QStringLiteral("type"), QStringLiteral("user")}, {QStringLiteral("model"), QStringLiteral("virtio")}},
                         QJsonObject{{QStringLiteral("type"), QStringLiteral("bridge")}, {QStringLiteral("model"), QStringLiteral("e1000")}}}}};
        } else reply = {{QStringLiteral("type"), QStringLiteral("unavailable")}, {QStringLiteral("reason"), QStringLiteral("NOT_AVAILABLE")}};
    } else if (words.at(1) == QLatin1String("compartment-resource-observations") && words.size() == 3) {
        if (words.at(2) == QLatin1String("web")) {
            const QJsonObject pressureSample{{QStringLiteral("avg10"), 1.2}, {QStringLiteral("avg60"), 0.4}, {QStringLiteral("avg300"), 0.2}, {QStringLiteral("totalUsec"), 5000}};
            reply = {{QStringLiteral("type"), QStringLiteral("bound-readings")}, {QStringLiteral("compartmentId"), words.at(2)},
                     {QStringLiteral("executionId"), QString(64, QLatin1Char('a'))}, {QStringLiteral("report"), QJsonObject{
                        {QStringLiteral("scope"), QStringLiteral("ENROLLED_PODMAN_CGROUP_AGGREGATE")}, {QStringLiteral("authority"), QStringLiteral("READ_ONLY")},
                        {QStringLiteral("memoryCurrentBytes"), QJsonObject{{QStringLiteral("state"), QStringLiteral("OBSERVED")}, {QStringLiteral("value"), 536870912}}},
                        {QStringLiteral("cpu"), QJsonObject{{QStringLiteral("state"), QStringLiteral("OBSERVED")}, {QStringLiteral("value"), QJsonObject{{QStringLiteral("usageUsec"), 12500000}}}}},
                        {QStringLiteral("ioPressure"), QJsonObject{{QStringLiteral("state"), QStringLiteral("OBSERVED")}, {QStringLiteral("value"), QJsonObject{{QStringLiteral("some"), pressureSample}}}}}
                     }}};
        } else reply = {{QStringLiteral("type"), QStringLiteral("unavailable")}, {QStringLiteral("reason"), QStringLiteral("COUNTER_NOT_EXPOSED")}};
    } else if (words.at(1) == QLatin1String("desktop-isolation") && words.size() == 4) {
        const bool vm = words.at(2) == QLatin1String("win");
        QJsonArray claims;
        const QStringList all = {QStringLiteral("SEPARATE_KERNEL"), QStringLiteral("MEDIATED_CLIPBOARD"), QStringLiteral("MEDIATED_FILES")};
        for (const QString &guarantee : all) {
            const bool proven = vm && guarantee == QLatin1String("SEPARATE_KERNEL");
            claims.append(QJsonObject{
                {QStringLiteral("guarantee"), guarantee},
                {QStringLiteral("required"), false},
                {QStringLiteral("verdict"), proven ? QStringLiteral("PROVEN") : QStringLiteral("NOT_PROVEN")},
                {QStringLiteral("evidence"), proven ? QStringLiteral("Observed on the running instance") : QStringLiteral("No evidence from the daemon")},
            });
        }
        QJsonArray residual;
        if (!vm) {
            residual.append(QJsonObject{{QStringLiteral("authority"), QStringLiteral("SHARED_HOST_KERNEL")}, {QStringLiteral("planned"), false}, {QStringLiteral("text"), QStringLiteral("Shares the host kernel: a kernel flaw affects the host.")}});
        }
        reply = {
            {QStringLiteral("type"), QStringLiteral("panel")},
            {QStringLiteral("compartmentId"), words.at(2)},
            {QStringLiteral("kind"), vm ? QStringLiteral("LIBVIRT_QEMU_SESSION") : QStringLiteral("ROOTLESS_PODMAN")},
            {QStringLiteral("runtimeState"), QStringLiteral("running")},
            {QStringLiteral("claims"), claims},
            {QStringLiteral("residual"), residual},
            {QStringLiteral("unmet"), QJsonArray()},
            {QStringLiteral("note"), QStringLiteral("Only guarantees the daemon observed are marked proven. A guarantee that is not proven is not claimed, even if it may hold.")},
        };
    } else if (words.at(1) == QLatin1String("reload-inventory")) {
        reply = reloadRejects.isEmpty()
            ? QJsonObject{{QStringLiteral("type"), QStringLiteral("reloaded")}, {QStringLiteral("compartments"), enrolled}}
            : QJsonObject{{QStringLiteral("type"), QStringLiteral("rejected")}, {QStringLiteral("reason"), reloadRejects}};
    } else if (words.at(1) == QLatin1String("compartment-capabilities") && words.size() == 4) {
        reply = {
            {QStringLiteral("type"), QStringLiteral("report")},
            {QStringLiteral("compartmentId"), words.at(2)},
            {QStringLiteral("runtimeState"), QStringLiteral("running")},
            {QStringLiteral("executionId"), words.at(2) == QLatin1String("win") ? QJsonValue(QString(64, QLatin1Char('e'))) : QJsonValue(QJsonValue::Null)},
        };
    } else if (words.at(1) == QLatin1String("desktop-validate") && words.size() == 4) {
        const bool bad = words.at(3) == QLatin1String("bad");
        reply = {{QStringLiteral("ok"), !bad}, {QStringLiteral("problems"), bad ? QJsonArray{QStringLiteral("Use a plain image reference")} : QJsonArray()}};
    } else {
        reply = {{QStringLiteral("error"), QStringLiteral("Unknown desktop command")}};
    }
    send(socket, reply);
    socket->flush();
}

void FakeDaemon::send(QLocalSocket *socket, const QJsonObject &reply)
{
    const QByteArray json = QJsonDocument(reply).toJson(QJsonDocument::Compact);
    if (socket->property("framed").toBool()) {
        char header[8];
        qToBigEndian<quint32>(quint32(json.size()), header);
        qToBigEndian<quint32>(1, header + 4);
        socket->write(QByteArray(header, 8) + json);
    } else {
        socket->write(json + '\n');
    }
}
