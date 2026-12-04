#include "ContainersController.h"

#include <QDir>
#include <QFile>
#include <QJsonArray>
#include <QJsonDocument>
#include <QProcess>
#include <QRegularExpression>
#include <QStandardPaths>

ContainersController::ContainersController(QObject *parent)
    : QObject(parent)
{
    m_timer.setInterval(3000);
    connect(&m_timer, &QTimer::timeout, this, &ContainersController::refresh);
}

WorkloadModel *ContainersController::model() const
{
    return const_cast<WorkloadModel *>(&m_model);
}

bool ContainersController::connected() const
{
    return m_connected;
}

QString ContainersController::error() const
{
    return m_error;
}

int ContainersController::runningCount() const
{
    return m_running;
}

QString ContainersController::socketPath() const
{
    return m_client.socketPath();
}

void ContainersController::setSocketPath(const QString &path)
{
    if (path != m_client.socketPath()) {
        m_client.setSocketPath(path);
        Q_EMIT socketPathChanged();
    }
}

int ContainersController::pollIntervalMs() const
{
    return m_timer.interval();
}

void ContainersController::setPollIntervalMs(int interval)
{
    if (interval >= 250 && interval != m_timer.interval()) {
        m_timer.setInterval(interval);
        Q_EMIT pollIntervalChanged();
    }
}

bool ContainersController::serviceDown() const
{
    return !m_connected && m_error == DaemonClient::notRunningMessage();
}

QString ContainersController::lastResult() const
{
    return m_lastResult;
}

bool ContainersController::lastResultIsError() const
{
    return m_lastResultIsError;
}

QString ContainersController::viewerCommand() const
{
    return m_viewerCommand;
}

void ContainersController::setViewerCommand(const QString &command)
{
    if (command != m_viewerCommand) {
        m_viewerCommand = command;
        Q_EMIT viewerCommandChanged();
    }
}

void ContainersController::setResult(const QString &text, bool isError)
{
    m_lastResult = text;
    m_lastResultIsError = isError;
    Q_EMIT lastResultChanged();
}

QVariantMap ContainersController::isolation() const
{
    return m_isolation;
}

QVariantMap ContainersController::validation() const
{
    return m_validation;
}

void ContainersController::startPolling()
{
    m_timer.start();
    refresh();
}

void ContainersController::stopPolling()
{
    m_timer.stop();
}

void ContainersController::setConnected(bool connected, const QString &error)
{
    if (m_connected != connected) {
        m_connected = connected;
        Q_EMIT connectedChanged();
    }
    if (m_error != error) {
        m_error = error;
        Q_EMIT errorChanged();
    }
}

void ContainersController::refresh()
{
    if (m_refreshing) {
        return;
    }
    m_refreshing = true;
    QString command = QStringLiteral("desktop-snapshot");
    if (m_cursor >= 0) {
        command += QLatin1Char(' ') + QString::number(m_cursor);
    }
    m_client.request(command, [this](const QJsonObject &reply, const QString &error) {
        m_refreshing = false;
        if (!error.isEmpty()) {
            // Keep what was last shown; say that it may be stale.
            setConnected(false, error);
            return;
        }
        setConnected(true, QString());
        m_model.setWorkloads(reply.value(QStringLiteral("workloads")).toArray());
        evaluateShutdowns();
        const int running = m_model.runningCount();
        if (running != m_running) {
            m_running = running;
            Q_EMIT runningCountChanged();
        }
        const bool first = m_cursor < 0;
        m_cursor = reply.value(QStringLiteral("cursor")).toInteger(0);
        if (!first && !reply.value(QStringLiteral("reset")).toBool()) {
            handleEvents(reply.value(QStringLiteral("events")).toArray());
        }
    });
}

void ContainersController::handleEvents(const QJsonArray &events)
{
    for (const QJsonValue &value : events) {
        const QJsonObject event = value.toObject();
        const QString name = event.value(QStringLiteral("name")).toString();
        const QString kind = event.value(QStringLiteral("kind")).toString();
        const QString to = event.value(QStringLiteral("to")).toString();
        if (kind == QLatin1String("STATE_CHANGED")) {
            Q_EMIT notification(name, event.value(QStringLiteral("from")).toString() + QStringLiteral(" → ") + to, to == QLatin1String("crashed"));
        } else if (kind == QLatin1String("APPEARED")) {
            Q_EMIT notification(name, QStringLiteral("Added to your containers and VMs"), false);
        } else if (kind == QLatin1String("REMOVED")) {
            Q_EMIT notification(name, QStringLiteral("Removed"), false);
        } else if (kind == QLatin1String("OPERATION_FAILED")) {
            Q_EMIT notification(name, event.value(QStringLiteral("message")).toString(), true);
        }
    }
}

void ContainersController::perform(const QString &id, const QString &action)
{
    const QString verb = action.toLower();
    const QJsonObject item = m_model.workload(id);
    const QString name = item.value(QStringLiteral("name")).toString(id);
    if (!m_model.allows(id, verb)) {
        setResult(QStringLiteral("%1: %2 is not available in the current state.").arg(name, verb), true);
        Q_EMIT notification(name, QStringLiteral("That action is not available in the current state."), true);
        return;
    }
    const QString instance = item.value(QStringLiteral("instanceId")).toString();
    const bool isVm = item.value(QStringLiteral("kind")).toString() == QLatin1String("LIBVIRT_QEMU_SESSION");
    m_shutdowns.remove(id);
    static const QHash<QString, QString> progressive = {
        {QStringLiteral("start"), QStringLiteral("Starting")},
        {QStringLiteral("stop"), QStringLiteral("Stopping")},
        {QStringLiteral("pause"), QStringLiteral("Pausing")},
        {QStringLiteral("resume"), QStringLiteral("Resuming")},
    };
    setResult(QStringLiteral("%1 %2\u2026").arg(progressive.value(verb), name), false);
    m_client.request(QStringLiteral("compartment-%1 %2 %3").arg(verb, id, instance), [this, id, name, verb, instance, isVm](const QJsonObject &reply, const QString &error) {
        const QString type = reply.value(QStringLiteral("type")).toString();
        if (!error.isEmpty()) {
            setResult(error, true);
            Q_EMIT notification(name, error, true);
        } else if (type == QLatin1String("completed") && verb == QLatin1String("stop") && isVm) {
            // The provider only accepted the request. A guest can ignore it, so nothing is "stopped" until it is observed shut off.
            PendingShutdown pending;
            pending.instanceId = instance;
            pending.name = name;
            pending.since.start();
            m_shutdowns.insert(id, pending);
            setResult(QStringLiteral("%1: Shutdown requested").arg(name), false);
            m_model.setFeedback(id, instance, QStringLiteral("Shutdown requested"));
        } else if (type == QLatin1String("completed")) {
            const QString state = reply.value(QStringLiteral("state")).toString();
            setResult(QStringLiteral("%1: %2 done%3").arg(name, verb, state.isEmpty() ? QString() : QStringLiteral(" (now %1)").arg(state)), false);
        } else {
            // The daemon records failed and unavailable results as events; an invalid request it does not.
            const QString reason = reply.value(QStringLiteral("reason")).toString(QStringLiteral("The daemon refused the request."));
            setResult(QStringLiteral("%1: %2").arg(name, reason), true);
            if (type == QLatin1String("invalid")) {
                Q_EMIT notification(name, reason, true);
            }
        }
        refresh();
    }, 35000);
}

void ContainersController::openViewer(const QString &id, const QString &which)
{
    const QJsonObject item = m_model.workload(id);
    const QString name = item.value(QStringLiteral("name")).toString(id);
    const bool serial = which == QLatin1String("console");
    const bool available = item.value(serial ? QStringLiteral("console") : QStringLiteral("display")).toBool();
    if (!available) {
        setResult(QStringLiteral("%1: a %2 is available only for a running virtual machine.").arg(name, serial ? QStringLiteral("console") : QStringLiteral("display")), true);
        return;
    }
    const QString helper = m_viewerCommand.isEmpty() ? QStandardPaths::findExecutable(QStringLiteral("mytop-view-compartment")) : m_viewerCommand;
    if (helper.isEmpty()) {
        setResult(QStringLiteral("The viewer is not installed. Install the mytop-container-agent-vm package."), true);
        return;
    }
    QProcess check;
    check.start(helper, {QStringLiteral("--available")});
    if (!check.waitForFinished(5000) || check.exitStatus() != QProcess::NormalExit || check.exitCode() != 0) {
        setResult(QStringLiteral("The viewer cannot start on this system: its dependencies are missing or it did not answer."), true);
        return;
    }
    const QString instance = item.value(QStringLiteral("instanceId")).toString();
    setResult(QStringLiteral("Opening the %1 of %2\u2026").arg(serial ? QStringLiteral("console") : QStringLiteral("display"), name), false);
    // The viewer is bound to one execution of the VM, which the daemon reports.
    m_client.request(QStringLiteral("compartment-capabilities %1 %2").arg(id, instance), [this, helper, id, instance, name, serial](const QJsonObject &reply, const QString &error) {
        const QString execution = reply.value(QStringLiteral("executionId")).toString();
        if (!error.isEmpty()) {
            setResult(error, true);
            return;
        }
        if (reply.value(QStringLiteral("type")).toString() != QLatin1String("report") || execution.isEmpty()) {
            setResult(QStringLiteral("%1: the daemon could not confirm which run of the VM to show. Try again in a moment.").arg(name), true);
            return;
        }
        QStringList arguments;
        if (serial) {
            arguments << QStringLiteral("--serial");
        }
        arguments << id << instance << execution;
        if (QProcess::startDetached(helper, arguments)) {
            setResult(QStringLiteral("Opened the %1 of %2.").arg(serial ? QStringLiteral("console") : QStringLiteral("display"), name), false);
        } else {
            setResult(QStringLiteral("%1: the viewer could not be started.").arg(name), true);
        }
    });
}

void ContainersController::loadIsolation(const QString &id)
{
    const QJsonObject item = m_model.workload(id);
    if (item.isEmpty()) {
        return;
    }
    m_client.request(QStringLiteral("desktop-isolation %1 %2").arg(id, item.value(QStringLiteral("instanceId")).toString()),
                     [this](const QJsonObject &reply, const QString &error) {
                         m_isolation = error.isEmpty() ? reply.toVariantMap()
                                                       : QVariantMap{{QStringLiteral("type"), QStringLiteral("unavailable")}, {QStringLiteral("reason"), error}};
                         Q_EMIT isolationChanged();
                     });
}

QString ContainersController::stagingDirectory()
{
    return QString::fromUtf8(qgetenv("XDG_RUNTIME_DIR")) + QStringLiteral("/mytop-container-agent/specs");
}

bool ContainersController::validateSpec(const QString &kind, const QString &name, const QString &specJson)
{
    return startValidation(kind, name, specJson, nullptr);
}

bool ContainersController::startValidation(const QString &kind, const QString &name, const QString &specJson, std::function<void(bool)> done)
{
    static const QRegularExpression plain(QStringLiteral("^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$"));
    auto fail = [this, done](const QString &problem) {
        m_validation = QVariantMap{{QStringLiteral("ok"), false}, {QStringLiteral("problems"), QStringList{problem}}};
        Q_EMIT validationChanged();
        if (done) {
            done(false);
        }
    };
    if ((kind != QLatin1String("vm") && kind != QLatin1String("container")) || !plain.match(name).hasMatch()) {
        fail(QStringLiteral("Use a plain name of letters, digits, dots, dashes or underscores."));
        return false;
    }
    const QString directory = stagingDirectory();
    if (qgetenv("XDG_RUNTIME_DIR").isEmpty() || !QDir().mkpath(directory)) {
        fail(QStringLiteral("Cannot prepare the spec staging directory."));
        return false;
    }
    QFile::setPermissions(directory, QFileDevice::ReadOwner | QFileDevice::WriteOwner | QFileDevice::ExeOwner);
    QFile file(directory + QLatin1Char('/') + name + QStringLiteral(".json"));
    if (!file.open(QIODevice::WriteOnly | QIODevice::Truncate)) {
        fail(QStringLiteral("Cannot write the staged spec."));
        return false;
    }
    file.setPermissions(QFileDevice::ReadOwner | QFileDevice::WriteOwner);
    file.write(specJson.toUtf8());
    file.close();
    m_client.request(QStringLiteral("desktop-validate %1 %2").arg(kind, name), [this, done](const QJsonObject &reply, const QString &error) {
        m_validation = error.isEmpty() ? reply.toVariantMap()
                                       : QVariantMap{{QStringLiteral("ok"), false}, {QStringLiteral("problems"), QStringList{error}}};
        Q_EMIT validationChanged();
        if (done) {
            done(error.isEmpty() && reply.value(QStringLiteral("ok")).toBool());
        }
    });
    return true;
}

int ContainersController::shutdownTimeoutMs() const
{
    return m_shutdownTimeoutMs;
}

void ContainersController::setShutdownTimeoutMs(int timeout)
{
    if (timeout > 0 && timeout != m_shutdownTimeoutMs) {
        m_shutdownTimeoutMs = timeout;
        Q_EMIT shutdownTimeoutChanged();
    }
}

/// Feedback for a requested VM shutdown follows what is observed, never what was requested.
void ContainersController::evaluateShutdowns()
{
    const auto ids = m_shutdowns.keys();
    for (const QString &id : ids) {
        const PendingShutdown pending = m_shutdowns.value(id);
        const QJsonObject item = m_model.workload(id);
        QString text;
        bool done = true;
        bool isError = false;
        if (item.isEmpty() || item.value(QStringLiteral("instanceId")).toString() != pending.instanceId) {
            // Gone, or replaced by another instance: say so once and never attach the old note to the new one.
            text = QStringLiteral("Unavailable");
            isError = true;
        } else {
            const QString state = item.value(QStringLiteral("state")).toString();
            if (state == QLatin1String("shutoff")) {
                text = QStringLiteral("Stopped");
            } else if (state == QLatin1String("shutting-down")) {
                text = QStringLiteral("Shutting down");
                done = false;
            } else if (pending.since.hasExpired(m_shutdownTimeoutMs)) {
                text = QStringLiteral("Shutdown not confirmed");
                isError = true;
            } else {
                text = QStringLiteral("Shutdown requested");
                done = false;
            }
        }
        setResult(QStringLiteral("%1: %2").arg(pending.name, text), isError);
        if (!item.isEmpty() && item.value(QStringLiteral("instanceId")).toString() == pending.instanceId) {
            m_model.setFeedback(id, pending.instanceId, text);
        }
        if (done) {
            m_shutdowns.remove(id);
        }
    }
}

bool ContainersController::creating() const
{
    return m_creating;
}

QString ContainersController::agentCommand() const
{
    return m_agentCommand;
}

void ContainersController::setAgentCommand(const QString &command)
{
    if (command != m_agentCommand) {
        m_agentCommand = command;
        Q_EMIT agentCommandChanged();
    }
}

QString ContainersController::compartmentIdFor(const QString &name)
{
    QString id = name.toLower();
    id.replace(QRegularExpression(QStringLiteral("[^a-z0-9]+")), QStringLiteral("-"));
    id.remove(QRegularExpression(QStringLiteral("^-+|-+$")));
    if (id.isEmpty() || !id.at(0).isLetter()) {
        id.prepend(QStringLiteral("c-"));
    }
    return id.left(64);
}

void ContainersController::createContainer(const QString &name, const QString &specJson)
{
    if (m_creating) {
        return;
    }
    m_creating = true;
    Q_EMIT creatingChanged();
    setResult(QStringLiteral("Checking %1\u2026").arg(name), false);
    auto finishCreate = [this](const QString &text, bool isError) {
        m_creating = false;
        Q_EMIT creatingChanged();
        setResult(text, isError);
        refresh();
    };
    startValidation(QStringLiteral("container"), name, specJson, [this, name, finishCreate](bool ok) {
        if (!ok) {
            const QStringList problems = m_validation.value(QStringLiteral("problems")).toStringList();
            finishCreate(QStringLiteral("%1 was not created: %2").arg(name, problems.join(QLatin1Char(' '))), true);
            return;
        }
        const QString agent = m_agentCommand.isEmpty() ? QStandardPaths::findExecutable(QStringLiteral("mytop-container-agent")) : m_agentCommand;
        if (agent.isEmpty()) {
            finishCreate(QStringLiteral("%1 was not created: the container agent command is not installed.").arg(name), true);
            return;
        }
        setResult(QStringLiteral("Creating %1\u2026").arg(name), false);
        auto *process = new QProcess(this);
        const QString staged = stagingDirectory() + QLatin1Char('/') + name + QStringLiteral(".json");
        connect(process, &QProcess::errorOccurred, this, [process, name, finishCreate](QProcess::ProcessError error) {
            if (error == QProcess::FailedToStart) {
                finishCreate(QStringLiteral("%1 was not created: the container agent could not be started.").arg(name), true);
                process->deleteLater();
            }
        });
        connect(process, &QProcess::finished, this, [this, process, name, finishCreate](int, QProcess::ExitStatus) {
            // The tool prints the daemon's own reply as its last line; read what it says rather than the exit code alone.
            const QList<QByteArray> lines = process->readAllStandardOutput().trimmed().split('\n');
            const QJsonObject reply = QJsonDocument::fromJson(lines.isEmpty() ? QByteArray() : lines.last()).object();
            process->deleteLater();
            if (reply.contains(QStringLiteral("containerId"))) {
                const QStringList shares = [&] {
                    QStringList list;
                    for (const QJsonValue &value : reply.value(QStringLiteral("shares")).toArray()) {
                        list << value.toString();
                    }
                    return list;
                }();
                // Make the daemon read the new inventory entry, then show it.
                m_client.request(QStringLiteral("reload-inventory"), [finishCreate, name, shares](const QJsonObject &, const QString &error) {
                    QString text = QStringLiteral("Created %1. It shares: %2.").arg(name, shares.isEmpty() ? QStringLiteral("nothing you did not choose") : shares.join(QStringLiteral(", ")));
                    if (!error.isEmpty()) {
                        text += QStringLiteral(" The daemon could not reload its list: ") + error;
                    }
                    finishCreate(text, !error.isEmpty());
                });
                return;
            }
            QStringList reasons;
            for (const QJsonValue &value : reply.value(QStringLiteral("reasons")).toArray()) {
                reasons << value.toString();
            }
            if (reasons.isEmpty()) {
                reasons << reply.value(QStringLiteral("reason")).toString(QStringLiteral("The container agent did not report why."));
            }
            finishCreate(QStringLiteral("%1 was not created: %2").arg(name, reasons.join(QLatin1Char(' '))), true);
        });
        process->start(agent, {QStringLiteral("integrated-create"), staged, compartmentIdFor(name)});
    });
}
