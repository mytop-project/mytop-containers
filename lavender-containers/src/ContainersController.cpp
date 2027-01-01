#include "ContainersController.h"
#include "LibvirtKinds.h"
#include "RainbowEnvironmentPlan.h"

#include <QClipboard>
#include <QRandomGenerator>
#include <QGuiApplication>

#include <QDateTime>
#include <QMap>

#include <QDir>
#include <QSet>
#include <QFile>
#include <QJsonArray>
#include <QFileInfo>
#include <QJsonDocument>
#include <QProcess>
#include <QStorageInfo>
#include <QRegularExpression>
#include <QStandardPaths>
#include <QSettings>

// The Environment Manager's settings file, also when the Settings module hosts the views.
static QSettings managerSettings()
{
    return QSettings(QStringLiteral("Onii Mediaworks"), QStringLiteral("rainbow-environment-manager"));
}

QString ContainersController::uiMode() const
{
    const QString stored = managerSettings().value(QStringLiteral("ui/mode")).toString();
    return RainbowPlan::uiModeFromName(stored) ? stored : QStringLiteral("simple");
}

void ContainersController::setUiMode(const QString &mode)
{
    if (!RainbowPlan::uiModeFromName(mode) || mode == uiMode()) return;
    QSettings settings(QStringLiteral("Onii Mediaworks"), QStringLiteral("rainbow-environment-manager"));
    settings.setValue(QStringLiteral("ui/mode"), mode);
    settings.sync();
    Q_EMIT uiModeChanged();
}

QVariantList ContainersController::imageCatalog() const
{
    QVariantList list;
    for (const RainbowPlan::ImageEntry &image : RainbowPlan::Contract::builtin().images()) {
        list.append(QVariantMap{{QStringLiteral("id"), image.id}, {QStringLiteral("name"), image.name}, {QStringLiteral("note"), image.note},
                                {QStringLiteral("ref"), image.ref}, {QStringLiteral("os"), image.os}, {QStringLiteral("family"), image.family},
                                {QStringLiteral("isDefault"), image.isDefault}});
    }
    return list;
}

QVariantMap ContainersController::hostReserve() const
{
    return RainbowPlan::Contract::builtin().hostReserve().toVariantMap();
}

QVariantList ContainersController::planQuestions() const
{
    QVariantList list;
    for (const RainbowPlan::Question &q : RainbowPlan::Contract::builtin().questions()) {
        QVariantList choices;
        for (const RainbowPlan::Choice &c : q.choices) {
            QVariantList implications;
            for (const RainbowPlan::Implication &i : c.implies)
                implications.append(QVariantMap{{QStringLiteral("key"), i.key}, {QStringLiteral("value"), i.value.toVariant()}});
            choices.append(QVariantMap{{QStringLiteral("id"), c.id}, {QStringLiteral("label"), c.label}, {QStringLiteral("help"), c.help},
                                       {QStringLiteral("implies"), implications}});
        }
        list.append(QVariantMap{{QStringLiteral("id"), q.id}, {QStringLiteral("key"), q.key}, {QStringLiteral("text"), q.text},
                                {QStringLiteral("multi"), q.multi}, {QStringLiteral("choices"), choices}});
    }
    return list;
}

QVariantList ContainersController::planProviders() const
{
    QVariantList list;
    const RainbowPlan::Contract &contract = RainbowPlan::Contract::builtin();
    for (const RainbowPlan::ProviderDescriptor &p : contract.providers())
        list.append(QVariantMap{{QStringLiteral("id"), p.id}, {QStringLiteral("name"), p.name}, {QStringLiteral("family"), p.family},
                                {QStringLiteral("isolation"), p.isolation}, {QStringLiteral("isolationLabel"), contract.isolationLabel(p.isolation)},
                                {QStringLiteral("os"), p.os}, {QStringLiteral("workloads"), p.workloads}, {QStringLiteral("display"), p.display},
                                {QStringLiteral("files"), p.files}, {QStringLiteral("network"), p.network},
                                {QStringLiteral("devices"), p.devices}, {QStringLiteral("persistence"), p.persistence}});
    return list;
}

// Direct provider selection is an explicit choice of isolation. The provider contract supplies its
// mandatory grants; use ordinary minimal defaults for optional access, then let the same planner validate.
QVariantMap ContainersController::directCreationAnswers(const QString &providerId) const
{
    const auto *provider = RainbowPlan::Contract::builtin().provider(providerId);
    if (!provider) return {};
    const bool vm = provider->family == QLatin1String("vm");
    QVariantMap answers{{QStringLiteral("workload"), vm ? QStringLiteral("operating-system") : QStringLiteral("cli-toolbox")},
                        {QStringLiteral("os"), QStringLiteral("linux")},
                        {QStringLiteral("display"), vm ? QStringLiteral("full-desktop") : QStringLiteral("none")},
                        {QStringLiteral("files"), QStringLiteral("none")},
                        {QStringLiteral("network"), QStringLiteral("internet")},
                        {QStringLiteral("devices"), QStringList{}},
                        {QStringLiteral("persistence"), QStringLiteral("keep")},
                        {QStringLiteral("trust"), provider->isolation == QLatin1String("integrated") ? QStringLiteral("trusted")
                                                : provider->isolation == QLatin1String("contained") ? QStringLiteral("unsure") : QStringLiteral("untrusted")}};
    const QVariantMap grants = provider->alwaysGrants.toVariantMap();
    for (auto it = grants.cbegin(); it != grants.cend(); ++it) answers.insert(it.key(), it.value());
    return answers;
}

// What the planner needs from this controller: the service's providers report and host probe, and this computer's size.
static RainbowPlan::Capabilities planCapabilities(const QVariantMap &providers, const QVariantMap &capabilities, const QString &dataPath)
{
    RainbowPlan::Capabilities caps;
    static const RainbowPlan::HostResources host = RainbowPlan::HostResources::detect(dataPath);
    caps.host = host;
    const QVariantMap probe = capabilities.value(QStringLiteral("host")).toMap();
    for (auto it = probe.begin(); it != probe.end(); ++it)
        if (it.value().toMap().value(QStringLiteral("status")).toString() == QLatin1String("AVAILABLE")) caps.evidence.insert(it.key());
    if (providers.value(QStringLiteral("supported")).toBool() && providers.contains(QStringLiteral("providers"))) {
        for (const QVariant &v : providers.value(QStringLiteral("providers")).toList()) {
            const QVariantMap r = v.toMap();
            caps.providers.insert(r.value(QStringLiteral("id")).toString(),
                                  {r.value(QStringLiteral("id")).toString(), r.value(QStringLiteral("status")).toString().toUpper(), r.value(QStringLiteral("reason")).toString()});
        }
    } else {
        // A service without the providers report: Podman is what it always offered, and libvirt (session) when the probe saw it.
        caps.providers.insert(QStringLiteral("podman-user"), {QStringLiteral("podman-user"), QStringLiteral("AVAILABLE"), QString()});
        const bool libvirt = caps.evidence.contains(QStringLiteral("LIBVIRT_SESSION"));
        caps.providers.insert(QStringLiteral("libvirt-session"), {QStringLiteral("libvirt-session"), libvirt ? QStringLiteral("AVAILABLE") : QStringLiteral("UNREACHABLE"),
                                                                  libvirt ? QString() : QStringLiteral("The host probe did not find the libvirt user session.")});
    }
    // A socket or installed binary is not proof that this user can open the session.
    // The separate libvirt query is read-only and reports the actual connection's capabilities.
    if (capabilities.value(QStringLiteral("loaded")).toBool()) {
        const QString error = capabilities.value(QStringLiteral("libvirtError")).toString();
        const bool hasGuests = !capabilities.value(QStringLiteral("arches")).toMap().isEmpty();
        if ((!error.isEmpty() || !hasGuests) && caps.providers.contains(QStringLiteral("libvirt-session"))) {
            auto &session = caps.providers[QStringLiteral("libvirt-session")];
            session.status = QStringLiteral("UNREACHABLE");
            session.reason = error.isEmpty() ? QStringLiteral("Libvirt reported no guest architectures for this session.") : error;
        }
    }
    return caps;
}

static RainbowPlan::Request planRequest(const QVariantMap &request)
{
    RainbowPlan::Request r;
    r.answers = QJsonObject::fromVariantMap(request.value(QStringLiteral("answers")).toMap());
    r.provider = request.value(QStringLiteral("provider")).toString();
    r.family = request.value(QStringLiteral("family")).toString();
    r.preset = request.value(QStringLiteral("preset")).toString();
    r.name = request.value(QStringLiteral("name")).toString().trimmed();
    const QVariantMap sizes = request.value(QStringLiteral("resources")).toMap();
    if (!sizes.isEmpty()) r.resources = RainbowPlan::Resources::fromJson(QJsonObject::fromVariantMap(sizes));
    return r;
}

QVariantMap ContainersController::plan(const QVariantMap &request) const
{
    const RainbowPlan::Planner planner;
    const RainbowPlan::Plan plan = planner.plan(planRequest(request), planCapabilities(m_providers, m_capabilities, QDir::homePath()));
    QVariantMap result = plan.toJson().toVariantMap();
    result.insert(QStringLiteral("visible"), QVariantMap{
        {QStringLiteral("simple"), planner.visibleQuestions(plan, RainbowPlan::UiMode::Simple)},
        {QStringLiteral("intermediate"), planner.visibleQuestions(plan, RainbowPlan::UiMode::Intermediate)},
        {QStringLiteral("advanced"), planner.visibleQuestions(plan, RainbowPlan::UiMode::Advanced)}});
    return result;
}

QString ContainersController::createFromPlan(const QVariantMap &request, const QVariantMap &input)
{
    const RainbowPlan::Planner planner;
    RainbowPlan::Request r = planRequest(request);
    r.name = input.value(QStringLiteral("name")).toString().trimmed();
    const RainbowPlan::Plan plan = planner.plan(r, planCapabilities(m_providers, m_capabilities, QDir::homePath()));
    RainbowPlan::CreateInput in;
    in.name = r.name;
    in.image = input.value(QStringLiteral("image")).toString().trimmed();
    in.videoNode = input.value("videoNode").toString();
    in.usbNode = input.value("usbNode").toString();
    if ((!in.videoNode.isEmpty() && !m_capabilities.value("videoNodes").toStringList().contains(in.videoNode))
        || (!in.usbNode.isEmpty() && !m_capabilities.value("usbNodes").toStringList().contains(in.usbNode)))
        return QStringLiteral("The selected device changed. Refresh and select it again.");
    if (!in.videoNode.isEmpty() && plan.family == QLatin1String("vm")) {
        // A VM gets a camera only as the USB device the service mapped this node to; the page never supplies that device.
        QVariantMap route;
        for (const QVariant &candidate : m_capabilities.value(QStringLiteral("cameraRoutes")).toList()) {
            if (candidate.toMap().value(QStringLiteral("videoNode")).toString() == in.videoNode) route = candidate.toMap();
        }
        in.videoUsbNode = route.value(QStringLiteral("usbNode")).toString();
        if (in.videoUsbNode.isEmpty() || !m_capabilities.value("usbNodes").toStringList().contains(in.videoUsbNode)) {
            const QString reason = route.value(QStringLiteral("reason")).toString();
            return reason.isEmpty() ? QStringLiteral("%1 is not a USB camera this computer can give to a virtual machine. Nothing is attached.").arg(in.videoNode)
                                    : reason + QStringLiteral(" Nothing is attached.");
        }
    }
    in.initializeShares = input.value("initializeShares").toBool();
    in.installGuestAgent = input.value("installGuestAgent").toBool();
    if (plan.ready()) {
        const QVariantMap stack = stackReadiness(plan.toJson().toVariantMap(), plan.family, false, in.initializeShares || in.installGuestAgent);
        if (!stack.value(QStringLiteral("loaded")).toBool() || stack.value(QStringLiteral("blocking")).toInt() > 0)
            return QStringLiteral("The host stack is not ready. Review Host setup and refresh the checks before creating.");
    }
    in.acceptUnverifiedImage = input.value("acceptUnverifiedImage").toBool();
    if ((in.initializeShares || in.installGuestAgent) && !planCapabilities(m_providers, m_capabilities, QDir::homePath()).evidence.contains("SEED_ISO"))
        return QStringLiteral("Install xorriso and refresh host capabilities to build first-boot media.");
    in.installer = input.value(QStringLiteral("installer")).toString().trimmed();
    for (const QVariant &v : input.value(QStringLiteral("folders")).toList()) {
        const QVariantMap f = v.toMap();
        in.folders.append({f.value(QStringLiteral("path")).toString(), f.value(QStringLiteral("readOnly"), true).toBool()});
    }
    in.diskPath = defaultDiskPath(r.name);
    in.runtimeDir = runtimeDir();
    const QStringList bridges = m_capabilities.value(QStringLiteral("bridges")).toStringList();
    // The probe lists named bridges, or "all" and then "!NAME" for each denied one; "all" is a policy, not a bridge to attach to.
    for (const QString &bridge : bridges) {
        if (!bridge.startsWith(QLatin1Char('!')) && bridge != QLatin1String("all")) { in.bridge = bridge; break; }
    }
    // With only "all" the default bridge stays; the daemon still refuses one the policy denies, and says so.
    const QString arch = m_capabilities.value(QStringLiteral("hostArch")).toString().toUpper();
    if (!arch.isEmpty()) in.hostArch = arch;
    QString error;
    const QJsonObject made = planner.createRequest(plan, in, &error);
    if (made.isEmpty()) return error;
    if (nameTaken(r.name)) return QStringLiteral("An environment called %1 already exists.").arg(r.name);
    const QString op = made.value(QStringLiteral("op")).toString();
    const QString spec = QString::fromUtf8(QJsonDocument(made.value(QStringLiteral("spec")).toObject()).toJson(QJsonDocument::Compact));
    if (op == QLatin1String("distrobox-create")) createDistrobox(r.name, made.value(QStringLiteral("image")).toString(), input.value(QStringLiteral("acceptUnverifiedImage")).toBool());
    else if (op == QLatin1String("vm")) createVm(r.name, spec);
    else createContainer(r.name, spec);
    return QString();
}

QVariantList ContainersController::panelsFor(const QString &kind, const QString &mode) const
{
    const QString provider = LibvirtKinds::isSession(kind) ? QStringLiteral("libvirt-session")
                           : LibvirtKinds::isSystem(kind) ? QStringLiteral("libvirt-system")
                           : kind == QLatin1String("INTEGRATED_CONTAINER") ? QStringLiteral("distrobox")
                           : QStringLiteral("podman-user");
    const RainbowPlan::Contract &contract = RainbowPlan::Contract::builtin();
    const RainbowPlan::ProviderDescriptor *descriptor = contract.provider(provider);
    const RainbowPlan::Planner planner;
    QVariantList list;
    for (const RainbowPlan::PanelState &state : planner.panels(provider, RainbowPlan::uiModeFromName(mode).value_or(RainbowPlan::UiMode::Simple))) {
        list.append(QVariantMap{{QStringLiteral("id"), state.panel.id}, {QStringLiteral("title"), state.panel.title},
                                {QStringLiteral("available"), state.available}, {QStringLiteral("missing"), state.missing},
                                {QStringLiteral("provider"), provider}, {QStringLiteral("providerName"), descriptor ? descriptor->name : provider}});
    }
    return list;
}

ContainersController::ContainersController(QObject *parent)
    : QObject(parent)
{
    m_filter.setSourceModel(&m_model);
    m_timer.setInterval(3000);
    connect(&m_timer, &QTimer::timeout, this, &ContainersController::refresh);
    // Only the Environment Manager window may change environments (tracker #1037): the daemon refuses anyone else, and the
    // panel applet and the Settings page then open the window on that environment, where the person does it.
    connect(&m_client, &DaemonClient::permissionDenied, this, &ContainersController::handOffToManager);
    // A VM that was defined but not finished enrolling survives closing Settings: reopening shows its UUID and the retry.
    QFile pending(stateFile());
    if (pending.open(QIODevice::ReadOnly)) {
        m_creation = QJsonDocument::fromJson(pending.readAll()).object().toVariantMap();
    }
}

WorkloadFilter *ContainersController::filteredModel() const
{
    return const_cast<WorkloadFilter *>(&m_filter);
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

void ContainersController::setTerminalCommand(const QString &command)
{
    if (command != m_terminalCommand) {
        m_terminalCommand = command;
        Q_EMIT terminalCommandChanged();
    }
}

void ContainersController::setApplicationDirs(const QStringList &dirs)
{
    if (dirs != m_applicationDirs) {
        m_applicationDirs = dirs;
        Q_EMIT applicationDirsChanged();
    }
}

void ContainersController::boxAction(const QString &id, const QString &instance, const QString &operation, const QString &file)
{
    const auto item = m_model.workload(id);
    const bool needsFile = operation == "export-app" || operation == "unexport-app";
    static const QRegularExpression path(QStringLiteral(R"(^/[A-Za-z0-9_./-]+\.desktop\z)"));
    if (instance.isEmpty() || item.value("instanceId").toString() != instance || item.value("kind").toString() != "INTEGRATED_CONTAINER"
        || (needsFile ? !path.match(file).hasMatch() : !file.isEmpty() || (operation != "upgrade" && operation != "list-apps" && operation != "check"))) {
        Q_EMIT boxResult(id, instance, operation, QStringLiteral("Check the selected box and enter an absolute .desktop file path from inside it."), {});
        return;
    }
    QString command = QStringLiteral("compartment-distrobox %1 %2 %3").arg(id, instance, operation);
    if (needsFile) command += QLatin1Char(' ') + file;
    m_client.request(command, [this, id, instance, operation](const QJsonObject &reply, const QString &error) {
        if (m_model.workload(id).value("instanceId").toString() != instance) return;
        const auto type = reply.value("type").toString();
        QString failure = error;
        if (error.isEmpty() && type == "command" && operation == "upgrade") {
            const auto args = reply.value("argv").toArray();
            if (args.size() == 3 && args.at(1).toString() == "upgrade" && args.first().toString().endsWith("/distrobox")) {
                launchInTerminal(m_model.workload(id).value("name").toString(), {args.first().toString(), operation, args.last().toString()});
            } else failure = QStringLiteral("Invalid upgrade command.");
        } else if (error.isEmpty() && !(type == "apps" && operation == "list-apps" && reply.value("apps").isArray())
                   && !(type == "completed" && reply.value("operation").toString() == operation && operation != "upgrade" && operation != "list-apps")) {
            failure = reply.value("reason").toString(QStringLiteral("The service did not confirm this Distrobox action."));
        }
        Q_EMIT boxResult(id, instance, operation, failure, reply.value("apps").toArray().toVariantList());
    }, 70000);
}

void ContainersController::openTerminal(const QString &id)
{
    const QJsonObject item = m_model.workload(id);
    const QString name = item.value(QStringLiteral("name")).toString(id);
    const QString kind = item.value(QStringLiteral("kind")).toString();
    const bool container = kind == QLatin1String("ROOTLESS_PODMAN") || kind == QLatin1String("INTEGRATED_CONTAINER");
    if (!container) {
        setResult(QStringLiteral("%1 has no terminal. A virtual machine has a console and a display instead.").arg(name), true);
        return;
    }
    // The service decides the command (`distrobox enter` for a Distrobox box, `podman exec` otherwise); this window only
    // chooses the terminal. A service without `compartment-enter` gets the old local path.
    const QString instance = item.value(QStringLiteral("instanceId")).toString();
    m_client.request(QStringLiteral("compartment-enter %1 %2").arg(id, instance), [this, id, name](const QJsonObject &reply, const QString &error) {
        const QString type = reply.value(QStringLiteral("type")).toString();
        if (error.isEmpty() && type == QLatin1String("command")) {
            QStringList argv;
            for (const QJsonValue &value : reply.value(QStringLiteral("argv")).toArray()) {
                argv << value.toString();
            }
            if (argv.isEmpty()) {
                setResultFor(id, QStringLiteral("%1: the environment service gave no command to open a terminal with.").arg(name), true);
                return;
            }
            launchInTerminal(name, argv);
        } else if (error.isEmpty() && type == QLatin1String("unavailable")) {
            setResultFor(id, reply.value(QStringLiteral("reason")).toString(QStringLiteral("%1 has no terminal now.").arg(name)), true);
        } else {
            openTerminalLocally(id);
        }
    }, 15000);
}

void ContainersController::openTerminalLocally(const QString &id)
{
    const QJsonObject item = m_model.workload(id);
    const QString name = item.value(QStringLiteral("name")).toString(id);
    if (item.value(QStringLiteral("state")).toString() != QLatin1String("running")) {
        setResult(QStringLiteral("%1 is not running. Start it to open a terminal.").arg(name), true);
        return;
    }
    const QString podman = QStandardPaths::findExecutable(QStringLiteral("podman"));
    if (podman.isEmpty()) {
        setResult(QStringLiteral("Podman is not installed, so a terminal cannot be opened in %1.").arg(name), true);
        return;
    }
    // The shell is the container's own and runs as the same user; nothing here widens what the container can reach.
    launchInTerminal(name, {podman, QStringLiteral("exec"), QStringLiteral("-it"), QStringLiteral("--"), item.value(QStringLiteral("instanceId")).toString(),
                            QStringLiteral("sh"), QStringLiteral("-c"), QStringLiteral("command -v bash >/dev/null 2>&1 && exec bash -l || exec sh")});
}

void ContainersController::launchInTerminal(const QString &name, const QStringList &argv)
{
    // The terminal program and the argument that precedes the command it runs.
    QString terminal = m_terminalCommand;
    QString separator;
    if (terminal.isEmpty()) {
        static const struct { const char *program; const char *separator; } known[] = {
            {"konsole", "-e"}, {"foot", ""}, {"kitty", ""}, {"alacritty", "-e"}, {"xterm", "-e"},
        };
        for (const auto &candidate : known) {
            terminal = QStandardPaths::findExecutable(QString::fromLatin1(candidate.program));
            if (!terminal.isEmpty()) {
                separator = QString::fromLatin1(candidate.separator);
                break;
            }
        }
    }
    if (terminal.isEmpty()) {
        setResult(QStringLiteral("No terminal program was found (konsole, foot, kitty, alacritty or xterm)."), true);
        return;
    }
    QStringList arguments;
    if (!separator.isEmpty()) {
        arguments << separator;
    }
    arguments << argv;
    // Like Plasma, start it in its own app scope of the user manager so the shell never shares this window's cgroup. Asked
    // once per run: a session without a reachable user manager starts the terminal directly.
    static int userScopes = -1;
    const QString systemdRun = QStandardPaths::findExecutable(QStringLiteral("systemd-run"));
    if (userScopes < 0 && !systemdRun.isEmpty()) {
        QProcess probe;
        probe.start(systemdRun, {QStringLiteral("--user"), QStringLiteral("--scope"), QStringLiteral("--quiet"), QStringLiteral("--collect"), QStringLiteral("true")});
        userScopes = probe.waitForFinished(3000) && probe.exitStatus() == QProcess::NormalExit && probe.exitCode() == 0 ? 1 : 0;
    }
    bool started = false;
    if (userScopes == 1 && !systemdRun.isEmpty()) {
        const QString unit = QStringLiteral("app-lavender-containers-terminal-%1.scope").arg(QRandomGenerator::global()->generate(), 8, 16, QLatin1Char('0'));
        QStringList scoped{QStringLiteral("--user"), QStringLiteral("--scope"), QStringLiteral("--collect"), QStringLiteral("--slice=app.slice"),
                           QStringLiteral("--unit=") + unit, QStringLiteral("--"), terminal};
        scoped << arguments;
        started = QProcess::startDetached(systemdRun, scoped);
    }
    if (!started) {
        started = QProcess::startDetached(terminal, arguments);
    }
    setResult(started ? QStringLiteral("Opened a terminal in %1.").arg(name) : QStringLiteral("%1: the terminal could not be started.").arg(name), !started);
}

void ContainersController::openManager(const QStringList &arguments)
{
    const QString program = m_managerCommand.isEmpty() ? QStringLiteral("rainbow-environment-manager") : m_managerCommand;
    if (!QProcess::startDetached(program, arguments)) {
        setResult(QStringLiteral("The Environment Manager could not be started."), true);
    }
}

void ContainersController::handOffToManager(const QString &command)
{
    if (qEnvironmentVariableIsSet("RAINBOW_ENVIRONMENT_MANAGER")) {
        // This is the window, and the daemon still refused it: it was not started as the packaged program in its own scope.
        setResult(QStringLiteral("The environments service did not recognise this window. Start the Environment Manager from the application menu."), true);
        return;
    }
    // The compartment is the request's first argument, in words or as the first string of a verb's JSON arguments.
    QString id = command.section(QLatin1Char(' '), 1, 1);
    if (id.startsWith(QLatin1Char('['))) {
        id = QJsonDocument::fromJson(command.section(QLatin1Char(' '), 1).toUtf8()).array().at(0).toString();
    }
    static const QRegularExpression compartment(QStringLiteral("^[a-z][a-z0-9-]{0,63}$"));
    const bool known = compartment.match(id).hasMatch() && !m_model.workload(id).isEmpty();
    openManager(known ? QStringList{QStringLiteral("--environment"), id} : QStringList{});
    setResult(QStringLiteral("Opened the Environment Manager: changes to environments are made in its window."), false);
}

void ContainersController::loadProviders()
{
    m_client.request(QStringLiteral("providers"), [this](const QJsonObject &reply, const QString &error) {
        QVariantMap result{{QStringLiteral("loaded"), true}, {QStringLiteral("supported"), true}};
        const QString type = reply.value(QStringLiteral("type")).toString();
        if (error.isEmpty() && type == QLatin1String("report")) {
            result.insert(QStringLiteral("providers"), reply.value(QStringLiteral("providers")).toArray().toVariantList());
        } else if (error.isEmpty() && type == QLatin1String("unavailable")) {
            result.insert(QStringLiteral("error"), reply.value(QStringLiteral("reason")).toString());
        } else {
            // An older service answers with an error for an operation it does not know.
            result.insert(QStringLiteral("supported"), false);
            result.insert(QStringLiteral("error"), error);
        }
        m_providers = result;
        Q_EMIT providersChanged();
    }, 30000);
}

QVariantList ContainersController::exportedAppsFor(const QString &id) const
{
    QVariantList apps;
    const QJsonObject item = m_model.workload(id);
    const QString name = item.value(QStringLiteral("name")).toString();
    if (name.isEmpty()) {
        return apps;
    }
    QStringList dirs = m_applicationDirs;
    if (dirs.isEmpty()) {
        dirs = QStandardPaths::standardLocations(QStandardPaths::ApplicationsLocation);
    }
    // distrobox-export writes: Exec=/usr/bin/distrobox-enter  -n NAME --  APP
    const QRegularExpression enter(QStringLiteral("distrobox-enter\\s+(?:\\S+\\s+)*?(?:-n|--name)\\s+\"?%1\"?(?:\\s|$)").arg(QRegularExpression::escape(name)));
    QSet<QString> seen;
    for (const QString &dirPath : std::as_const(dirs)) {
        const QStringList files = QDir(dirPath).entryList({QStringLiteral("*.desktop")}, QDir::Files, QDir::Name);
        for (const QString &fileName : files) {
            if (apps.size() >= 200 || seen.contains(fileName)) {
                continue;
            }
            QFile file(QDir(dirPath).filePath(fileName));
            if (file.size() > 65536 || !file.open(QIODevice::ReadOnly | QIODevice::Text)) {
                continue;
            }
            QString appName;
            bool matches = false;
            bool hidden = false;
            bool inEntry = false;
            while (!file.atEnd()) {
                const QString line = QString::fromUtf8(file.readLine()).trimmed();
                if (line.startsWith(QLatin1Char('['))) {
                    inEntry = line == QLatin1String("[Desktop Entry]");
                } else if (inEntry && line.startsWith(QLatin1String("Name=")) && appName.isEmpty()) {
                    appName = line.mid(5);
                } else if (inEntry && line.startsWith(QLatin1String("Exec=")) && enter.match(line).hasMatch()) {
                    matches = true;
                } else if (inEntry && (line == QLatin1String("NoDisplay=true") || line == QLatin1String("Hidden=true"))) {
                    hidden = true;
                }
            }
            if (matches && !hidden) {
                seen.insert(fileName);
                apps.append(QVariantMap{{QStringLiteral("name"), appName.isEmpty() ? fileName : appName}, {QStringLiteral("file"), fileName}});
            }
        }
    }
    return apps;
}

void ContainersController::setResult(const QString &text, bool isError)
{
    m_lastResult = text;
    m_lastResultIsError = isError;
    m_lastAction.clear();
    m_lastWorkload.clear();
    m_lastDetail.clear();
    Q_EMIT lastResultChanged();
}

void ContainersController::logActivity(const QString &id, const QString &text, bool isError)
{
    if (id.isEmpty() || text.isEmpty()) {
        return;
    }
    QVariantMap entry;
    entry.insert(QStringLiteral("workloadId"), id);
    entry.insert(QStringLiteral("time"), QDateTime::currentDateTime().toString(QStringLiteral("yyyy-MM-dd HH:mm:ss")));
    entry.insert(QStringLiteral("text"), text);
    entry.insert(QStringLiteral("isError"), isError);
    m_activity.prepend(entry);
    while (m_activity.size() > 200) {
        m_activity.removeLast();
    }
    Q_EMIT activityChanged();
}

void ContainersController::setResultFor(const QString &id, const QString &text, bool isError)
{
    setResult(text, isError);
    logActivity(id, text, isError);
}

QString ContainersController::stateSummary() const
{
    const int total = m_model.rowCount();
    if (total == 0) {
        return QStringLiteral("No environments");
    }
    QMap<QString, int> byState;
    for (int row = 0; row < total; ++row) {
        ++byState[m_model.data(m_model.index(row), WorkloadModel::StateLabelRole).toString()];
    }
    QStringList parts{total == 1 ? QStringLiteral("1 environment") : QStringLiteral("%1 environments").arg(total)};
    for (auto it = byState.cbegin(); it != byState.cend(); ++it) {
        parts << QStringLiteral("%1 %2").arg(it.value()).arg(it.key().toLower());
    }
    return parts.join(QStringLiteral(" \u00b7 "));
}

QVariantList ContainersController::providerSummary() const
{
    QMap<QString, QPair<QString, int>> byKind;
    for (int row = 0; row < m_model.rowCount(); ++row) {
        const QString kind = m_model.data(m_model.index(row), WorkloadModel::KindRole).toString();
        auto &entry = byKind[kind];
        entry.first = m_model.data(m_model.index(row), WorkloadModel::KindLabelRole).toString();
        ++entry.second;
    }
    QVariantList list;
    for (auto it = byKind.cbegin(); it != byKind.cend(); ++it) {
        list.append(QVariantMap{{QStringLiteral("kind"), it.key()}, {QStringLiteral("label"), it.value().first}, {QStringLiteral("count"), it.value().second}});
    }
    return list;
}

QVariantList ContainersController::activity() const
{
    QVariantList all;
    for (const QVariant &value : m_activity) {
        QVariantMap entry = value.toMap();
        const QString name = m_model.workload(entry.value(QStringLiteral("workloadId")).toString()).value(QStringLiteral("name")).toString();
        entry.insert(QStringLiteral("name"), name.isEmpty() ? entry.value(QStringLiteral("workloadId")).toString() : name);
        all.append(entry);
    }
    return all;
}

void ContainersController::copyText(const QString &text) const
{
    if (QClipboard *clipboard = QGuiApplication::clipboard()) {
        clipboard->setText(text);
    }
}

QVariantMap ContainersController::stateCounts() const
{
    int running = 0, paused = 0, stopped = 0, attention = 0;
    for (int row = 0; row < m_model.rowCount(); ++row) {
        const QString bucket = WorkloadModel::stateBucket(m_model.data(m_model.index(row), WorkloadModel::WorkloadStateRole).toString());
        if (bucket == QLatin1String("running")) {
            ++running;
        } else if (bucket == QLatin1String("paused")) {
            ++paused;
        } else if (bucket == QLatin1String("attention")) {
            ++attention;
        } else {
            ++stopped;
        }
    }
    return {{QStringLiteral("total"), m_model.rowCount()}, {QStringLiteral("running"), running}, {QStringLiteral("paused"), paused},
            {QStringLiteral("stopped"), stopped}, {QStringLiteral("attention"), attention}};
}

QVariantList ContainersController::activityFor(const QString &id) const
{
    QVariantList mine;
    for (const QVariant &entry : m_activity) {
        if (entry.toMap().value(QStringLiteral("workloadId")).toString() == id) {
            mine.append(entry);
        }
    }
    return mine;
}

void ContainersController::setResultWithAction(const QString &text, const QString &detail, const QString &action, const QString &workload)
{
    setResult(text, true);
    logActivity(workload, text, true);
    m_lastDetail = detail;
    m_lastAction = action;
    m_lastWorkload = workload;
    Q_EMIT lastResultChanged();
}

QString ContainersController::lastResultAction() const
{
    return m_lastAction;
}

QString ContainersController::lastResultWorkload() const
{
    return m_lastWorkload;
}

QString ContainersController::lastResultDetail() const
{
    return m_lastDetail;
}

QString ContainersController::forceStopAsked() const
{
    return m_forceStopAsked;
}

void ContainersController::askForceStop()
{
    // The result line's button: the list opens the same one-question confirm as More > Force stop.
    if (m_lastAction == QLatin1String("forceStop") && m_model.allows(m_lastWorkload, QStringLiteral("force_stop"))) {
        m_forceStopAsked = m_lastWorkload;
        Q_EMIT forceStopAskedChanged();
    }
}

void ContainersController::clearForceStopAsked()
{
    if (!m_forceStopAsked.isEmpty()) {
        m_forceStopAsked.clear();
        Q_EMIT forceStopAskedChanged();
    }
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
        if (error.isEmpty() && !reply.value(QStringLiteral("workloads")).isArray()) {
            setConnected(false, QStringLiteral("The service did not return an environment list."));
            return;
        }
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
        setResultFor(id, QStringLiteral("Couldn't %1 %2: it is not available in the current state.").arg(verb, name), true);
        Q_EMIT notification(name, QStringLiteral("That action is not available in the current state."), true);
        return;
    }
    const QString instance = item.value(QStringLiteral("instanceId")).toString();
    const bool isVm = LibvirtKinds::isVm(item.value(QStringLiteral("kind")).toString());
    m_shutdowns.remove(id);
    static const QHash<QString, QString> progressive = {
        {QStringLiteral("start"), QStringLiteral("Starting")},
        {QStringLiteral("stop"), QStringLiteral("Stopping")},
        {QStringLiteral("pause"), QStringLiteral("Pausing")},
        {QStringLiteral("resume"), QStringLiteral("Resuming")},
    };
    setResultFor(id, QStringLiteral("%1 %2\u2026").arg(progressive.value(verb), name), false);
    m_client.request(QStringLiteral("compartment-%1 %2 %3").arg(verb, id, instance), [this, id, name, verb, instance, isVm](const QJsonObject &reply, const QString &error) {
        const QString type = reply.value(QStringLiteral("type")).toString();
        if (!error.isEmpty()) {
            setResultFor(id, QStringLiteral("Couldn't %1 %2: %3").arg(verb, name, error), true);
            Q_EMIT notification(name, error, true);
        } else if (type == QLatin1String("completed") && verb == QLatin1String("stop") && isVm) {
            // The provider only accepted the request. A guest can ignore it, so nothing is "stopped" until it is observed shut off.
            PendingShutdown pending;
            pending.instanceId = instance;
            pending.name = name;
            pending.since.start();
            m_shutdowns.insert(id, pending);
            setResultFor(id, QStringLiteral("%1: Shutdown requested").arg(name), false);
            m_model.setFeedback(id, instance, QStringLiteral("Shutdown requested"));
        } else if (type == QLatin1String("completed")) {
            const QString state = reply.value(QStringLiteral("state")).toString();
            // Only a state that plainly contradicts the request counts; an unfamiliar state is shown, not judged.
            static const QHash<QString, QStringList> contradicting = {
                {QStringLiteral("start"), {QStringLiteral("exited"), QStringLiteral("stopped"), QStringLiteral("created"), QStringLiteral("configured"), QStringLiteral("shutoff"), QStringLiteral("paused")}},
                {QStringLiteral("resume"), {QStringLiteral("paused"), QStringLiteral("exited"), QStringLiteral("stopped"), QStringLiteral("shutoff")}},
                {QStringLiteral("pause"), {QStringLiteral("running"), QStringLiteral("exited"), QStringLiteral("stopped"), QStringLiteral("shutoff")}},
                {QStringLiteral("stop"), {QStringLiteral("running"), QStringLiteral("paused")}},
            };
            if (contradicting.value(verb).contains(state)) {
                // The provider said yes and the state says otherwise: trust the state.
                setResultFor(id, QStringLiteral("Couldn't %1 %2: it did not take effect (it is %3)").arg(verb, name, state), true);
                refresh();
                return;
            }
            // The acknowledgement: past tense, no full stop.
            static const QHash<QString, QString> past = {
                {QStringLiteral("start"), QStringLiteral("Started")}, {QStringLiteral("stop"), QStringLiteral("Stopped")},
                {QStringLiteral("pause"), QStringLiteral("Paused")}, {QStringLiteral("resume"), QStringLiteral("Resumed")},
            };
            setResultFor(id, QStringLiteral("%1 %2").arg(past.value(verb), name), false);
        } else {
            // The daemon records failed and unavailable results as events; an invalid request it does not.
            const QString reason = reply.value(QStringLiteral("reason")).toString(QStringLiteral("The daemon refused the request."));
            if (verb == QLatin1String("stop") && isVm && reason.contains(QLatin1String("did not confirm")) && m_model.allows(id, QStringLiteral("force_stop"))) {
                // The guest ignored the request: say so, and offer the one thing that can help. The reason stays under Details.
                setResultWithAction(QStringLiteral("Couldn't stop %1. It didn't shut down.").arg(name), reason, QStringLiteral("forceStop"), id);
            } else {
                setResultFor(id, QStringLiteral("Couldn't %1 %2: %3").arg(verb, name, reasonWithoutLead(reason)), true);
            }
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
        setResult(QStringLiteral("The viewer is not installed. Install the rainbow-virtd-vm package."), true);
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
    // The panel belongs to one environment: drop the old one now, and ignore a late answer for another.
    m_isolationFor = id;
    m_isolation = {};
    Q_EMIT isolationChanged();
    m_client.request(QStringLiteral("desktop-isolation %1 %2").arg(id, item.value(QStringLiteral("instanceId")).toString()),
                     [this, id](const QJsonObject &reply, const QString &error) {
                         if (m_isolationFor != id) {
                             return;
                         }
                         m_isolation = error.isEmpty() ? reply.toVariantMap()
                                                       : QVariantMap{{QStringLiteral("type"), QStringLiteral("unavailable")}, {QStringLiteral("reason"), error}};
                         Q_EMIT isolationChanged();
                     });
}

void ContainersController::loadResourceObservation(const QString &id)
{
    const quint64 request = ++m_resourceObservationRequest;
    m_resourceObservation = {};
    Q_EMIT resourceObservationChanged();
    const QJsonObject item = m_model.workload(id);
    const QString instance = item.value(QStringLiteral("instanceId")).toString();
    if (item.value(QStringLiteral("kind")).toString() != QLatin1String("ROOTLESS_PODMAN") || instance.isEmpty()) return;
    // This is a point-in-time read from the existing, execution-bound cgroup provider, not a continuous poll.
    m_resourceObservation = {{QStringLiteral("id"), id}, {QStringLiteral("instance"), instance}, {QStringLiteral("pending"), true}};
    Q_EMIT resourceObservationChanged();
    m_client.request(QStringLiteral("compartment-resource-observations %1").arg(id), [this, request, id, instance](const QJsonObject &reply, const QString &error) {
        if (request != m_resourceObservationRequest || m_model.workload(id).value(QStringLiteral("instanceId")).toString() != instance) return;
        const QJsonObject report = reply.value(QStringLiteral("report")).toObject();
        const bool bound = error.isEmpty() && reply.value(QStringLiteral("type")).toString() == QLatin1String("bound-readings")
            && reply.value(QStringLiteral("compartmentId")).toString() == id
            && report.value(QStringLiteral("scope")).toString() == QLatin1String("ENROLLED_PODMAN_CGROUP_AGGREGATE")
            && report.value(QStringLiteral("authority")).toString() == QLatin1String("READ_ONLY")
            && QRegularExpression(QStringLiteral("^[a-f0-9]{64}$")).match(reply.value(QStringLiteral("executionId")).toString()).hasMatch();
        m_resourceObservation = {{QStringLiteral("id"), id}, {QStringLiteral("instance"), instance}, {QStringLiteral("pending"), false}};
        if (bound) m_resourceObservation.insert(QStringLiteral("report"), report.toVariantMap());
        else m_resourceObservation.insert(QStringLiteral("unavailable"), true);
        Q_EMIT resourceObservationChanged();
    }, 15000);
}

void ContainersController::loadVmConfiguration(const QString &id)
{
    const quint64 request = ++m_vmConfigurationRequest;
    m_vmConfiguration = {};
    Q_EMIT vmConfigurationChanged();
    const QJsonObject item = m_model.workload(id);
    const QString instance = item.value(QStringLiteral("instanceId")).toString();
    if (!LibvirtKinds::isVm(item.value(QStringLiteral("kind")).toString())
        || !QRegularExpression(QStringLiteral("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")).match(instance).hasMatch()) return;

    // Read the persistent libvirt definition for this enrolled instance, not live utilization.
    m_vmConfiguration = {{QStringLiteral("id"), id}, {QStringLiteral("instance"), instance}, {QStringLiteral("pending"), true}};
    Q_EMIT vmConfigurationChanged();
    m_client.request(QStringLiteral("compartment-vm-config %1 %2").arg(id, instance),
                     [this, request, id, instance](const QJsonObject &reply, const QString &error) {
        if (request != m_vmConfigurationRequest || m_model.workload(id).value(QStringLiteral("instanceId")).toString() != instance) return;
        const bool matched = error.isEmpty() && reply.value(QStringLiteral("type")).toString() == QLatin1String("report")
            && reply.value(QStringLiteral("compartmentId")).toString() == id
            && reply.value(QStringLiteral("instanceId")).toString() == instance;
        m_vmConfiguration = {{QStringLiteral("id"), id}, {QStringLiteral("instance"), instance}, {QStringLiteral("pending"), false}};
        if (matched) m_vmConfiguration.insert(QStringLiteral("report"), reply.toVariantMap());
        else m_vmConfiguration.insert(QStringLiteral("unavailable"), true);
        Q_EMIT vmConfigurationChanged();
    }, 15000);
}

void ContainersController::loadEnvironment(const QString &id)
{
    const quint64 request = ++m_environmentRequest;
    m_environment = {{QStringLiteral("id"), id}, {QStringLiteral("pending"), true}};
    m_environmentCapabilities = {{QStringLiteral("id"), id}, {QStringLiteral("pending"), true}};
    Q_EMIT environmentChanged();
    if (m_model.workload(id).isEmpty()) {
        return;
    }
    m_client.verb({QStringLiteral("environment"), id}, [this, request, id](const QJsonObject &reply, const QString &error) {
        if (request != m_environmentRequest) return;
        QVariantMap next = {{QStringLiteral("id"), id}, {QStringLiteral("pending"), false}};
        if (error.isEmpty() && reply.value(QStringLiteral("type")).toString() == QLatin1String("environment")
            && reply.value(QStringLiteral("id")).toString() == id) {
            next.insert(reply.toVariantMap());
            next.insert(QStringLiteral("pending"), false);
        } else {
            next.insert(QStringLiteral("unavailable"), error.isEmpty() ? reply.value(QStringLiteral("reason")).toString() : error);
        }
        m_environment = next;
        Q_EMIT environmentChanged();
    }, 30000);
    m_client.verb({QStringLiteral("capabilities"), id}, [this, request, id](const QJsonObject &reply, const QString &error) {
        if (request != m_environmentRequest) return;
        QVariantMap next = {{QStringLiteral("id"), id}, {QStringLiteral("pending"), false}};
        if (error.isEmpty() && reply.value(QStringLiteral("type")).toString() == QLatin1String("capabilities")
            && reply.value(QStringLiteral("id")).toString() == id) {
            next.insert(reply.toVariantMap());
            next.insert(QStringLiteral("pending"), false);
        } else {
            next.insert(QStringLiteral("unavailable"), error.isEmpty() ? reply.value(QStringLiteral("reason")).toString() : error);
        }
        m_environmentCapabilities = next;
        Q_EMIT environmentChanged();
    }, 30000);
}

void ContainersController::setEnvironmentField(const QString &id, const QString &field, const QString &value)
{
    setEnvironmentFields(id, {QVariantList{field, value}});
}

void ContainersController::setEnvironmentFields(const QString &id, const QVariantList &changes)
{
    const QString name = m_model.workload(id).value(QStringLiteral("name")).toString(id);
    if (changes.isEmpty()) {
        loadEnvironment(id);
        return;
    }
    const QVariantList first = changes.first().toList();
    const QString field = first.value(0).toString();
    const QVariantList rest = changes.mid(1);
    m_client.verb({QStringLiteral("environment-set"), id, field, first.value(1).toString()},
                  [this, id, name, field, rest](const QJsonObject &reply, const QString &error) {
        if (!error.isEmpty() || reply.value(QStringLiteral("type")).toString() != QLatin1String("environmentUpdated")) {
            const QString why = error.isEmpty() ? reply.value(QStringLiteral("reason")).toString(QStringLiteral("the service gave no reason.")) : error;
            setResultFor(id, QStringLiteral("Couldn't change %1's %2: %3").arg(name, field, why), true);
            loadEnvironment(id);
            return;
        }
        setResultFor(id, QStringLiteral("Changed %1's %2.").arg(name, field), false);
        setEnvironmentFields(id, rest);
    }, 30000);
}

void ContainersController::setImageCommand(const QString &command)
{
    if (command != m_imageCommand) {
        m_imageCommand = command;
        Q_EMIT imageCommandChanged();
    }
}

void ContainersController::loadLocalImages()
{
    const QString podman = m_imageCommand.isEmpty() ? QStandardPaths::findExecutable(QStringLiteral("podman")) : m_imageCommand;
    if (podman.isEmpty()) {
        return;
    }
    auto *process = new QProcess(this);
    connect(process, &QProcess::errorOccurred, this, [process](QProcess::ProcessError error) {
        if (error == QProcess::FailedToStart) {
            process->deleteLater();
        }
    });
    connect(process, &QProcess::finished, this, [this, process](int exitCode, QProcess::ExitStatus status) {
        const QByteArray out = process->readAllStandardOutput();
        process->deleteLater();
        if (exitCode != 0 || status != QProcess::NormalExit) {
            return;
        }
        QVariantList images;
        QSet<QString> seen;
        for (const QJsonValue &value : QJsonDocument::fromJson(out).array()) {
            const QJsonObject item = value.toObject();
            QJsonArray names = item.value(QStringLiteral("Names")).toArray();
            if (names.isEmpty()) {
                names = item.value(QStringLiteral("RepoTags")).toArray();
            }
            for (const QJsonValue &name : names) {
                const QString reference = name.toString();
                if (reference.isEmpty() || reference.startsWith(QLatin1Char('<')) || seen.contains(reference)) {
                    continue;
                }
                seen.insert(reference);
                images.append(QVariantMap{{QStringLiteral("reference"), reference}, {QStringLiteral("size"), item.value(QStringLiteral("Size")).toDouble()}});
            }
        }
        std::sort(images.begin(), images.end(), [](const QVariant &a, const QVariant &b) {
            return a.toMap().value(QStringLiteral("reference")).toString().compare(b.toMap().value(QStringLiteral("reference")).toString(), Qt::CaseInsensitive) < 0;
        });
        m_localImages = images;
        Q_EMIT localImagesChanged();
    });
    process->start(podman, {QStringLiteral("images"), QStringLiteral("--format"), QStringLiteral("json")});
}

QString ContainersController::stagingDirectory()
{
    return QString::fromUtf8(qgetenv("XDG_RUNTIME_DIR")) + QStringLiteral("/rainbow-virtd/specs");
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
                text = pending.forced ? QStringLiteral("Power off requested") : QStringLiteral("Shutdown requested");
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

QVariantMap ContainersController::creation() const
{
    return m_creation;
}

QString ContainersController::stateFile()
{
    QString base = QString::fromUtf8(qgetenv("XDG_STATE_HOME"));
    if (base.isEmpty()) {
        base = QDir::homePath() + QStringLiteral("/.local/state");
    }
    return base + QStringLiteral("/lavender-containers/pending-creation.json");
}

void ContainersController::saveCreation() const
{
    const QString path = stateFile();
    // Only an unfinished creation is worth keeping: it holds the UUID of a VM that exists but is not managed yet.
    if (!m_creation.value(QStringLiteral("retryable")).toBool()) {
        QFile::remove(path);
        return;
    }
    QDir().mkpath(QFileInfo(path).absolutePath());
    QFile file(path);
    if (file.open(QIODevice::WriteOnly | QIODevice::Truncate)) {
        file.setPermissions(QFileDevice::ReadOwner | QFileDevice::WriteOwner);
        file.write(QJsonDocument(QJsonObject::fromVariantMap(m_creation)).toJson(QJsonDocument::Compact));
    }
}

void ContainersController::updateCreation(const QVariantMap &changes)
{
    for (auto it = changes.cbegin(); it != changes.cend(); ++it) {
        m_creation.insert(it.key(), it.value());
    }
    saveCreation();
    Q_EMIT creationChanged();
}

// The daemon's command line client. The old name is still installed for one release as a symlink, but is also the only
// name on a machine that has not upgraded yet.
static QString findAgent()
{
    const QString current = QStandardPaths::findExecutable(QStringLiteral("rainbow-virtd"));
    return current.isEmpty() ? QStandardPaths::findExecutable(QStringLiteral("mytop-container-agent")) : current;
}

QString ContainersController::agentPath() const
{
    return m_agentCommand.isEmpty() ? findAgent() : m_agentCommand;
}

void ContainersController::runAgent(const QStringList &arguments, AgentDone done)
{
    if (m_agentCommand.isEmpty()) {
        // The native daemon answers the command-line verbs itself (tracker #1037, J4c), so the request goes over its socket
        // with this program's own identity: a command-line helper started from here would not be trusted.
        m_client.verb(arguments, [done](const QJsonObject &reply, const QString &error) {
            if (!error.isEmpty()) {
                done({}, error, false);
                return;
            }
            const QString type = reply.value(QStringLiteral("type")).toString();
            if (type == QLatin1String("failed") && reply.contains(QStringLiteral("reason")) && !reply.contains(QStringLiteral("exitCode"))) {
                // What the command-line client printed on stderr before exiting with status 1.
                done({}, plainClause(reply.value(QStringLiteral("reason")).toString()), false);
                return;
            }
            const bool refused = type.endsWith(QLatin1String("Refused")) || type.endsWith(QLatin1String("Failed")) || type == QLatin1String("unavailable")
                || type == QLatin1String("rejected") || type == QLatin1String("invalid") || type == QLatin1String("unknown") || type == QLatin1String("failed");
            done(reply, QString(), !refused);
        });
        return;
    }
    // A command set explicitly (tests, or an older daemon's client) runs as a program, as before.
    const QString agent = agentPath();
    if (agent.isEmpty()) {
        done({}, QStringLiteral("the container agent command is not installed."), false);
        return;
    }
    auto *process = new QProcess(this);
    connect(process, &QProcess::errorOccurred, this, [process, done](QProcess::ProcessError error) {
        if (error == QProcess::FailedToStart) {
            process->deleteLater();
            done({}, QStringLiteral("the container agent could not be started."), false);
        }
    });
    connect(process, &QProcess::finished, this, [process, done](int exitCode, QProcess::ExitStatus status) {
        // The tool prints the daemon's own reply as its last line of output; failures go to stderr.
        const QList<QByteArray> lines = process->readAllStandardOutput().trimmed().split('\n');
        const QJsonObject reply = QJsonDocument::fromJson(lines.isEmpty() ? QByteArray() : lines.last()).object();
        const QString diagnostic = QString::fromUtf8(process->readAllStandardError());
        QString errorText = plainClause(diagnostic);
        if (process->arguments().value(0) == QLatin1String("discover") || process->arguments().value(0) == QLatin1String("enroll")) {
            // Provider stderr can include a traceback before the agent's generic failure.
            if (diagnostic.contains(QRegularExpression(QStringLiteral("permission denied|access denied|not authorized|authentication failed"),
                                                       QRegularExpression::CaseInsensitiveOption))) {
                errorText = QStringLiteral("Permission denied. Check access for your user session.");
            } else if (diagnostic.contains(QStringLiteral("Could not launch the")) || diagnostic.contains(QStringLiteral("No module named"))) {
                errorText = QStringLiteral("Provider unavailable. Check that the provider is installed for this session.");
            }
        }
        process->deleteLater();
        done(reply, errorText, exitCode == 0 && status == QProcess::NormalExit);
    });
    process->start(agent, arguments);
}

void ContainersController::reloadAndVerify(const QString &id, const QString &instanceId, std::function<void(const QString &, const QString &)> done, bool expectPresent)
{
    m_client.request(QStringLiteral("reload-inventory"), [id, instanceId, done, expectPresent](const QJsonObject &reply, const QString &error) {
        if (!error.isEmpty()) {
            done(QStringLiteral("error"), error);
            return;
        }
        if (reply.value(QStringLiteral("type")).toString() == QLatin1String("rejected")) {
            done(QStringLiteral("rejected"), reply.value(QStringLiteral("reason")).toString(QStringLiteral("The daemon rejected the inventory.")));
            return;
        }
        const QJsonArray compartments = reply.value(QStringLiteral("compartments")).toArray();
        for (const QJsonValue &value : compartments) {
            const QJsonObject item = value.toObject();
            if (item.value(QStringLiteral("id")).toString() == id
                && item.value(QStringLiteral("runtime")).toObject().value(QStringLiteral("instanceId")).toString() == instanceId) {
                if (expectPresent) {
                    done(QStringLiteral("ok"), QString());
                } else {
                    done(QStringLiteral("stillListed"), QStringLiteral("The daemon reloaded its list and the workload is still in it."));
                }
                return;
            }
        }
        if (!expectPresent) {
            done(QStringLiteral("ok"), QString());
            return;
        }
        // A reload that does not list the new workload changed nothing: that is not a success.
        done(QStringLiteral("missing"), QStringLiteral("The daemon reloaded its list but it does not include the new workload."));
    });
}

void ContainersController::createContainer(const QString &name, const QString &specJson)
{
    if (m_creating) {
        return;
    }
    m_creating = true;
    Q_EMIT creatingChanged();
    setResult(QStringLiteral("Checking %1…").arg(name), false);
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
        setResult(QStringLiteral("Creating %1…").arg(name), false);
        const QString staged = stagingDirectory() + QLatin1Char('/') + name + QStringLiteral(".json");
        runAgent({QStringLiteral("integrated-create"), staged, compartmentIdFor(name)}, [this, name, finishCreate](const QJsonObject &reply, const QString &errorText, bool) {
            if (!reply.contains(QStringLiteral("containerId"))) {
                QStringList reasons;
                for (const QJsonValue &value : reply.value(QStringLiteral("reasons")).toArray()) {
                    reasons << value.toString();
                }
                if (reasons.isEmpty()) {
                    reasons << reply.value(QStringLiteral("reason")).toString(errorText.isEmpty() ? QStringLiteral("The container agent did not report why.") : errorText);
                }
                finishCreate(QStringLiteral("%1 was not created: %2").arg(name, reasons.join(QLatin1Char(' '))), true);
                return;
            }
            QStringList shares;
            for (const QJsonValue &value : reply.value(QStringLiteral("shares")).toArray()) {
                shares << value.toString();
            }
            const QString instance = reply.value(QStringLiteral("containerId")).toString();
            reloadAndVerify(compartmentIdFor(name), instance, [name, shares, finishCreate](const QString &status, const QString &text) {
                if (status == QLatin1String("ok")) {
                    finishCreate(QStringLiteral("Created %1. It shares: %2.").arg(name, shares.isEmpty() ? QStringLiteral("nothing you did not choose") : shares.join(QStringLiteral(", "))), false);
                } else {
                    finishCreate(QStringLiteral("%1 exists but is not managed yet: the daemon did not take it into its list (%2).").arg(name, text), true);
                }
            });
        });
    });
}

void ContainersController::createDistrobox(const QString &name, const QString &image, bool acceptUnverified)
{
    if (m_creating) {
        return;
    }
    static const QRegularExpression plain(QStringLiteral("^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$"));
    if (!plain.match(name).hasMatch() || image.trimmed().isEmpty()) {
        setResult(QStringLiteral("Use a plain name of letters, digits, dots, dashes or underscores, and an image."), true);
        return;
    }
    const QString directory = stagingDirectory();
    if (qgetenv("XDG_RUNTIME_DIR").isEmpty() || !QDir().mkpath(directory)) {
        setResult(QStringLiteral("Cannot prepare the spec staging directory."), true);
        return;
    }
    QFile::setPermissions(directory, QFileDevice::ReadOwner | QFileDevice::WriteOwner | QFileDevice::ExeOwner);
    const QString staged = directory + QLatin1Char('/') + name + QStringLiteral(".distrobox.json");
    QFile file(staged);
    if (!file.open(QIODevice::WriteOnly | QIODevice::Truncate)) {
        setResult(QStringLiteral("Cannot write the staged spec."), true);
        return;
    }
    file.setPermissions(QFileDevice::ReadOwner | QFileDevice::WriteOwner);
    QJsonObject spec{{QStringLiteral("name"), name}, {QStringLiteral("image"), image.trimmed()}};
    if (acceptUnverified) spec.insert(QStringLiteral("acceptUnverifiedImage"), true);
    file.write(QJsonDocument(spec).toJson(QJsonDocument::Compact));
    file.close();

    m_creating = true;
    Q_EMIT creatingChanged();
    setResult(QStringLiteral("Creating %1 with Distrobox…").arg(name), false);
    auto finishCreate = [this](const QString &text, bool isError) {
        m_creating = false;
        Q_EMIT creatingChanged();
        setResult(text, isError);
        refresh();
    };
    runAgent({QStringLiteral("distrobox-create"), staged, compartmentIdFor(name)}, [this, name, finishCreate](const QJsonObject &reply, const QString &errorText, bool) {
        if (!reply.contains(QStringLiteral("containerId"))) {
            QStringList reasons;
            for (const QJsonValue &value : reply.value(QStringLiteral("reasons")).toArray()) {
                reasons << value.toString();
            }
            if (reasons.isEmpty()) {
                reasons << reply.value(QStringLiteral("reason")).toString(errorText.isEmpty() ? QStringLiteral("The environment service did not report why.") : errorText);
            }
            finishCreate(QStringLiteral("%1 was not created: %2").arg(name, reasons.join(QLatin1Char(' '))), true);
            return;
        }
        const QString instance = reply.value(QStringLiteral("containerId")).toString();
        reloadAndVerify(compartmentIdFor(name), instance, [name, finishCreate](const QString &status, const QString &text) {
            if (status == QLatin1String("ok")) {
                finishCreate(QStringLiteral("Created %1 with Distrobox. It shares your home folder.").arg(name), false);
            } else {
                finishCreate(QStringLiteral("%1 exists but is not managed yet: the service did not take it into its list (%2).").arg(name, text), true);
            }
        });
    });
}

void ContainersController::createVm(const QString &name, const QString &specJson)
{
    if (m_creating) {
        return;
    }
    // The spec's own connection decides the backend for define, discovery and enrollment alike. An unknown connection
    // is refused here; it is never read as the session.
    const QString backend = LibvirtKinds::kindForConnection(QJsonDocument::fromJson(specJson.toUtf8()).object().value(QStringLiteral("connection")).toString());
    if (backend.isEmpty()) {
        setResult(QStringLiteral("%1 was not defined: the request names a libvirt connection this page does not know. Nothing was created.").arg(name), true);
        return;
    }
    m_creating = true;
    Q_EMIT creatingChanged();
    m_lastSpec = specJson;
    m_creation = QVariantMap{{QStringLiteral("kind"), QStringLiteral("vm")}, {QStringLiteral("backend"), backend}, {QStringLiteral("name"), name}, {QStringLiteral("id"), compartmentIdFor(name)},
                             {QStringLiteral("uuid"), QString()}, {QStringLiteral("define"), QStringLiteral("pending")}, {QStringLiteral("enroll"), QStringLiteral("pending")},
                             {QStringLiteral("inventory"), QStringLiteral("pending")}, {QStringLiteral("retryable"), false}, {QStringLiteral("disks"), QStringList()}};
    Q_EMIT creationChanged();
    setResult(QStringLiteral("Checking %1…").arg(name), false);
    startValidation(QStringLiteral("vm"), name, specJson, [this, name, backend](bool ok) {
        if (!ok) {
            const QStringList problems = m_validation.value(QStringLiteral("problems")).toStringList();
            updateCreation({{QStringLiteral("define"), QStringLiteral("refused")}});
            m_creating = false;
            Q_EMIT creatingChanged();
            setResult(QStringLiteral("%1 was not defined: %2").arg(name, problems.join(QLatin1Char(' '))), true);
            return;
        }
        // Pre-flight, before anything is created.
        auto refuse = [this, name](const QString &why) {
            updateCreation({{QStringLiteral("define"), QStringLiteral("refused")}});
            m_creating = false;
            Q_EMIT creatingChanged();
            setResult(QStringLiteral("%1 was not defined: %2").arg(name, why), true);
        };
        if (!m_model.workload(compartmentIdFor(name)).isEmpty()) {
            refuse(QStringLiteral("a workload with that name is already in your list. This page never redefines an existing VM."));
            return;
        }
        double neededGiB = 0;
        QString firstNewDisk;
        const QJsonObject spec = QJsonDocument::fromJson(m_lastSpec.toUtf8()).object();
        for (const QJsonValue &value : spec.value(QStringLiteral("disks")).toArray()) {
            const double size = value.toObject().value(QStringLiteral("createSizeGiB")).toDouble();
            if (size > 0) {
                neededGiB += size;
                if (firstNewDisk.isEmpty()) {
                    firstNewDisk = value.toObject().value(QStringLiteral("path")).toString();
                }
            }
        }
        if (neededGiB > 0) {
            const double free = freeDiskGiB(firstNewDisk);
            if (free >= 0 && free < neededGiB + 1) {
                refuse(QStringLiteral("there is not enough free disk space: the new disk needs %1 GiB and 1 GiB of room, and only %2 GiB is free where it would go.").arg(neededGiB).arg(free, 0, 'f', 1));
                return;
            }
        }
        runAgent({QStringLiteral("discover"), backend}, [this, name, refuse, backend](const QJsonObject &reply, const QString &errorText, bool ok) {
            if (ok && reply.value(QStringLiteral("backend")).toString() == backend) {
                for (const QJsonValue &value : reply.value(QStringLiteral("workloads")).toArray()) {
                    if (value.toObject().value(QStringLiteral("name")).toString() == name) {
                        refuse(QStringLiteral("a VM with that name already exists on %1. This page never redefines an existing VM; choose another name.").arg(LibvirtKinds::uri(backend)));
                        return;
                    }
                }
            } else if (LibvirtKinds::isSystem(backend)) {
                // The system connection is opened with your own libvirt authorization. If libvirt will not let you list
                // it, it will not let you define there either: say so now instead of finding out halfway through.
                refuse(QStringLiteral("libvirt did not let this user open qemu:///system. %1").arg(errorText.isEmpty() ? QStringLiteral("Check polkit or your libvirt group membership; nothing was created.") : errorText));
                return;
            }
            startVmDefinition(name);
        });
    });
}

void ContainersController::startVmDefinition(const QString &name)
{
    // The daemon refuses a new disk whose folder does not exist, and the first one lives in a folder this page owns.
    const QJsonObject spec = QJsonDocument::fromJson(m_lastSpec.toUtf8()).object();
    for (const QJsonValue &value : spec.value(QStringLiteral("disks")).toArray()) {
        const QJsonObject disk = value.toObject();
        if (disk.value(QStringLiteral("createSizeGiB")).toDouble() > 0) {
            QDir().mkpath(QFileInfo(disk.value(QStringLiteral("path")).toString()).absolutePath());
        }
    }
    setResult(QStringLiteral("Defining %1…").arg(name), false);
    const QString staged = stagingDirectory() + QLatin1Char('/') + name + QStringLiteral(".json");
    runAgent({QStringLiteral("vm-define"), staged}, [this, name](const QJsonObject &reply, const QString &errorText, bool) {
        const QString uuid = reply.value(QStringLiteral("uuid")).toString();
        if (uuid.isEmpty()) {
            QStringList reasons;
            for (const QJsonValue &value : reply.value(QStringLiteral("reasons")).toArray()) {
                reasons << value.toString();
            }
            if (reasons.isEmpty()) {
                reasons << reply.value(QStringLiteral("reason")).toString(errorText.isEmpty() ? QStringLiteral("The container agent did not report why.") : errorText);
            }
            updateCreation({{QStringLiteral("define"), QStringLiteral("failed")}});
            m_creating = false;
            Q_EMIT creatingChanged();
            setResult(QStringLiteral("%1 was not defined: %2").arg(name, reasons.join(QLatin1Char(' '))), true);
            return;
        }
        QStringList disks;
        for (const QJsonValue &value : reply.value(QStringLiteral("createdDisks")).toArray()) {
            disks << value.toString();
        }
        QStringList notes;
        for (const QJsonValue &value : reply.value(QStringLiteral("notes")).toArray()) {
            notes << value.toString();
        }
        // From here the VM exists. Whatever happens next, its UUID is kept and shown.
        updateCreation({{QStringLiteral("uuid"), uuid}, {QStringLiteral("define"), QStringLiteral("ok")}, {QStringLiteral("disks"), disks}, {QStringLiteral("notes"), notes}, {QStringLiteral("retryable"), true}});
        enrollAndReload();
    });
}

void ContainersController::enrollAndReload()
{
    const QString id = m_creation.value(QStringLiteral("id")).toString();
    const QString name = m_creation.value(QStringLiteral("name")).toString();
    const QString uuid = m_creation.value(QStringLiteral("uuid")).toString();
    auto reload = [this, id, name, uuid]() {
        reloadAndVerify(id, uuid, [this, name, uuid](const QString &status, const QString &text) {
            m_creating = false;
            Q_EMIT creatingChanged();
            if (status == QLatin1String("ok")) {
                updateCreation({{QStringLiteral("inventory"), QStringLiteral("ok")}, {QStringLiteral("retryable"), false}});
                const QString notes = m_creation.value(QStringLiteral("notes")).toStringList().join(QLatin1Char(' '));
                setResult(QStringLiteral("%1 was defined, enrolled and is in the daemon's list. VM ID: %2%3").arg(name, uuid, notes.isEmpty() ? QString() : QStringLiteral(" ") + notes), false);
            } else {
                updateCreation({{QStringLiteral("inventory"), status}, {QStringLiteral("retryable"), true}});
                setResult(QStringLiteral("%1 is defined (VM ID %2) and enrolled, but the daemon's list was not refreshed: %3 You can retry; nothing is defined again.").arg(name, uuid, text), true);
            }
            refresh();
        });
    };
    if (m_creation.value(QStringLiteral("enroll")).toString() == QLatin1String("ok")) {
        reload();
        return;
    }
    setResult(QStringLiteral("Enrolling %1…").arg(name), false);
    // The daemon checks the VM really runs its own kernel before it will start or resume it.
    // Enrolled on the connection it was defined on. A pending record saved before system support has no backend: it was
    // a session VM, and stays one.
    const QString backend = m_creation.value(QStringLiteral("backend"), QStringLiteral("LIBVIRT_QEMU_SESSION")).toString();
    if (!LibvirtKinds::isVm(backend)) {
        setResult(QStringLiteral("%1 is defined (VM ID %2) but cannot be enrolled: its saved record names an unknown libvirt connection. Nothing was changed.").arg(name, uuid), true);
        m_creating = false;
        Q_EMIT creatingChanged();
        return;
    }
    runAgent({QStringLiteral("enroll"), id, name, backend, uuid, QStringLiteral("--require"), QStringLiteral("SEPARATE_KERNEL")}, [this, name, uuid, reload](const QJsonObject &, const QString &errorText, bool ok) {
        if (!ok) {
            m_creating = false;
            Q_EMIT creatingChanged();
            updateCreation({{QStringLiteral("enroll"), QStringLiteral("failed")}, {QStringLiteral("retryable"), true}});
            setResult(QStringLiteral("%1 is defined (VM ID %2) but not enrolled: %3 You can retry enrollment; nothing is defined again and your disks are untouched.").arg(name, uuid, errorText.isEmpty() ? QStringLiteral("the agent gave no reason.") : errorText), true);
            return;
        }
        updateCreation({{QStringLiteral("enroll"), QStringLiteral("ok")}});
        reload();
    });
}

void ContainersController::retryEnrollment()
{
    if (m_creating || !m_creation.value(QStringLiteral("retryable")).toBool() || m_creation.value(QStringLiteral("uuid")).toString().isEmpty()) {
        return;
    }
    m_creating = true;
    Q_EMIT creatingChanged();
    enrollAndReload();
}

QString ContainersController::defaultDiskPath(const QString &name) const
{
    QString base = QString::fromUtf8(qgetenv("XDG_DATA_HOME"));
    if (base.isEmpty()) {
        base = QDir::homePath() + QStringLiteral("/.local/share");
    }
    return base + QStringLiteral("/lavender-containers/disks/") + name + QStringLiteral(".qcow2");
}

QVariantMap ContainersController::capabilities() const
{
    return m_capabilities;
}

void ContainersController::loadCapabilities()
{
    if (m_capsPending > 0) {
        return;
    }
    m_capsPending = 2;
    m_hostCaps.clear();
    m_libvirtCaps.clear();
    m_client.request(QStringLiteral("host-capabilities"), [this](const QJsonObject &reply, const QString &error) {
        QVariantMap host;
        QStringList bridges, videoNodes, usbNodes;
        QVariantList cameraRoutes;
        QString problem = error;
        if (error.isEmpty()) {
            if (reply.value(QStringLiteral("type")).toString() == QLatin1String("report")) {
                const QJsonObject report = reply.value(QStringLiteral("report")).toObject();
                for (const QJsonValue &value : report.value(QStringLiteral("evidence")).toArray()) {
                    const QJsonObject item = value.toObject();
                    host.insert(item.value(QStringLiteral("capability")).toString(),
                                QVariantMap{{QStringLiteral("status"), item.value(QStringLiteral("status")).toString()},
                                            {QStringLiteral("detail"), item.value(QStringLiteral("detail")).toString()}});
                }
                // Newer services also check the exact tools the VM backend and viewers use.
                for (const QJsonValue &value : report.value(QStringLiteral("tools")).toArray()) {
                    const QJsonObject item = value.toObject();
                    const QString id = item.value(QStringLiteral("id")).toString();
                    if (!id.isEmpty()) host.insert(id, item.toVariantMap());
                }
                videoNodes = report.value("videoNodes").toVariant().toStringList();
                usbNodes = report.value("usbNodes").toVariant().toStringList();
                // Which USB device (if any) the service's own probe says each camera node belongs to, and what else that device
                // carries. Only nodes the probe listed are kept, so a route never outlives its node.
                for (const QJsonValue &value : report.value(QStringLiteral("cameras")).toArray()) {
                    const QJsonObject item = value.toObject();
                    const QString node = item.value(QStringLiteral("videoNode")).toString();
                    if (!videoNodes.contains(node)) continue;
                    cameraRoutes.append(QVariantMap{{QStringLiteral("videoNode"), node},
                                                    {QStringLiteral("usbNode"), item.value(QStringLiteral("usbNode")).toString()},
                                                    {QStringLiteral("product"), item.value(QStringLiteral("product")).toString()},
                                                    {QStringLiteral("alsoCarries"), item.value(QStringLiteral("alsoCarries")).toVariant().toStringList()},
                                                    {QStringLiteral("reason"), item.value(QStringLiteral("reason")).toString()}});
                }
                for (const QJsonValue &value : report.value(QStringLiteral("bridges")).toArray()) {
                    bridges << value.toString();
                }
            } else {
                problem = reply.value(QStringLiteral("reason")).toString(QStringLiteral("The host probe is unavailable."));
            }
        }
        const QVariantMap distribution = reply.value(QStringLiteral("report")).toObject().value(QStringLiteral("distribution")).toObject().toVariantMap();
        m_hostCaps = QVariantMap{{"videoNodes", videoNodes}, {"usbNodes", usbNodes}, {QStringLiteral("cameraRoutes"), cameraRoutes}, {QStringLiteral("host"), host}, {QStringLiteral("distribution"), distribution}, {QStringLiteral("bridges"), bridges}, {QStringLiteral("error"), problem}};
        --m_capsPending;
        finishCapabilities();
    }, 20000);
    m_client.request(QStringLiteral("libvirt-capabilities"), [this](const QJsonObject &reply, const QString &error) {
        QVariantMap arches;
        QString problem = error;
        QString hostArch;
        if (error.isEmpty()) {
            if (reply.value(QStringLiteral("type")).toString() == QLatin1String("report")) {
                const QJsonObject report = reply.value(QStringLiteral("report")).toObject();
                hostArch = report.value(QStringLiteral("hostArch")).toString();
                for (const QJsonValue &value : report.value(QStringLiteral("guests")).toArray()) {
                    const QJsonObject guest = value.toObject();
                    const bool kvm = guest.value(QStringLiteral("kvm")).toBool();
                    const bool tcg = guest.value(QStringLiteral("tcg")).toBool();
                    QStringList machines;
                    for (const QJsonValue &machine : guest.value(QStringLiteral("machines")).toArray()) {
                        machines << machine.toString();
                    }
                    auto list = [&guest](const char *key) {
                        QStringList items;
                        for (const QJsonValue &item : guest.value(QLatin1String(key)).toArray()) {
                            items << item.toString();
                        }
                        return items;
                    };
                    arches.insert(guest.value(QStringLiteral("arch")).toString(),
                                  QVariantMap{{QStringLiteral("kvm"), kvm}, {QStringLiteral("tcg"), tcg}, {QStringLiteral("machines"), machines},
                                              // What libvirt itself says this architecture can do on this computer.
                                              {QStringLiteral("domainCapabilitiesKnown"), guest.value(QStringLiteral("domainCapabilitiesKnown")).toBool()},
                                              {QStringLiteral("firmwareLoaders"), list("firmwareLoaders")}, {QStringLiteral("firmwareAutoselect"), guest.value(QStringLiteral("firmwareAutoselect")).toBool()},
                                              {QStringLiteral("graphics"), list("graphics")}, {QStringLiteral("video"), list("video")}, {QStringLiteral("diskBuses"), list("diskBuses")},
                                              {QStringLiteral("tpmModels"), list("tpmModels")}, {QStringLiteral("filesystemDrivers"), list("filesystemDrivers")},
                                              {QStringLiteral("defaultMachine"), guest.value(QStringLiteral("defaultMachine")).toString()},
                                              {QStringLiteral("execution"), kvm ? QStringLiteral("NATIVE_KVM") : tcg ? QStringLiteral("EMULATED_TCG") : QStringLiteral("UNAVAILABLE")}});
                }
            } else {
                problem = reply.value(QStringLiteral("reason")).toString(QStringLiteral("libvirt is unavailable."));
            }
        }
        m_libvirtCaps = QVariantMap{{QStringLiteral("arches"), arches}, {QStringLiteral("hostArch"), hostArch}, {QStringLiteral("error"), problem}};
        --m_capsPending;
        finishCapabilities();
    }, 28000);
}

void ContainersController::finishCapabilities()
{
    if (m_capsPending > 0) {
        return;
    }
    m_capabilities = QVariantMap{
        {QStringLiteral("loaded"), true},
        {QStringLiteral("host"), m_hostCaps.value(QStringLiteral("host"))},
        {QStringLiteral("distribution"), m_hostCaps.value(QStringLiteral("distribution"))},
        {"videoNodes", m_hostCaps.value("videoNodes")},
        {"usbNodes", m_hostCaps.value("usbNodes")},
        {QStringLiteral("cameraRoutes"), m_hostCaps.value(QStringLiteral("cameraRoutes"))},
        {QStringLiteral("bridges"), m_hostCaps.value(QStringLiteral("bridges"))},
        {QStringLiteral("hostError"), m_hostCaps.value(QStringLiteral("error"))},
        {QStringLiteral("arches"), m_libvirtCaps.value(QStringLiteral("arches"))},
        {QStringLiteral("hostArch"), m_libvirtCaps.value(QStringLiteral("hostArch"))},
        {QStringLiteral("libvirtError"), m_libvirtCaps.value(QStringLiteral("error"))},
    };
    Q_EMIT capabilitiesChanged();
}

bool ContainersController::fileExists(const QString &path) const
{
    return !path.isEmpty() && QFileInfo(path).isFile();
}

double ContainersController::freeDiskGiB(const QString &path) const
{
    QFileInfo info(path);
    QDir dir = info.absoluteDir();
    while (!dir.exists() && dir.cdUp()) {
    }
    if (!dir.exists()) {
        return -1;
    }
    const QStorageInfo storage(dir.absolutePath());
    return storage.isValid() ? double(storage.bytesAvailable()) / (1024.0 * 1024.0 * 1024.0) : -1;
}

QString ContainersController::runtimeDir() const
{
    return QString::fromUtf8(qgetenv("XDG_RUNTIME_DIR"));
}

bool ContainersController::nameTaken(const QString &name) const
{
    if (name.isEmpty()) {
        return false;
    }
    const QString id = compartmentIdFor(name);
    for (int row = 0; row < m_model.rowCount(); ++row) {
        const QModelIndex index = m_model.index(row, 0);
        if (m_model.data(index, WorkloadModel::WorkloadIdRole).toString() == id
            || m_model.data(index, WorkloadModel::NameRole).toString().compare(name, Qt::CaseInsensitive) == 0) {
            return true;
        }
    }
    return false;
}

void ContainersController::unenroll(const QString &id)
{
    const QJsonObject item = m_model.workload(id);
    if (item.isEmpty()) {
        setResult(QStringLiteral("That workload is no longer in the list."), true);
        return;
    }
    const QString name = item.value(QStringLiteral("name")).toString(id);
    const QString instance = item.value(QStringLiteral("instanceId")).toString();
    const bool vm = LibvirtKinds::isVm(item.value(QStringLiteral("kind")).toString());
    const QString kept = vm ? QStringLiteral("The VM and its disks were not deleted.") : QStringLiteral("The container was not deleted.");
    setResult(QStringLiteral("Removing %1 from the list…").arg(name), false);
    runAgent({QStringLiteral("unenroll"), id, item.value(QStringLiteral("kind")).toString(), instance}, [this, id, instance, name, kept](const QJsonObject &, const QString &errorText, bool ok) {
        if (!ok) {
            setResult(QStringLiteral("%1 was not removed from the list: %2").arg(name, errorText.isEmpty() ? QStringLiteral("the agent gave no reason.") : errorText), true);
            return;
        }
        reloadAndVerify(id, instance, [this, name, kept](const QString &status, const QString &text) {
            if (status == QLatin1String("ok")) {
                setResult(QStringLiteral("Removed %1 from the list. %2").arg(name, kept), false);
            } else {
                setResult(QStringLiteral("%1 was taken out of the agent's configuration, but the daemon did not confirm it: %2").arg(name, text), true);
            }
            refresh();
        }, false);
    });
}

void ContainersController::forceStop(const QString &id)
{
    const QJsonObject item = m_model.workload(id);
    const QString name = item.value(QStringLiteral("name")).toString(id);
    if (!m_model.allows(id, QStringLiteral("force_stop"))) {
        setResultFor(id, QStringLiteral("Couldn't force stop %1: a forced power off is not available in the current state.").arg(name), true);
        return;
    }
    const QString instance = item.value(QStringLiteral("instanceId")).toString();
    setResultFor(id, QStringLiteral("Powering off %1…").arg(name), false);
    // Bound to the execution the daemon reports now, so a VM that was restarted meanwhile is never powered off by mistake.
    m_client.request(QStringLiteral("compartment-capabilities %1 %2").arg(id, instance), [this, id, instance, name](const QJsonObject &caps, const QString &error) {
        const QString execution = caps.value(QStringLiteral("executionId")).toString();
        if (!error.isEmpty() || execution.isEmpty()) {
            setResultFor(id, QStringLiteral("Couldn't force stop %1: %2").arg(name, error.isEmpty() ? QStringLiteral("the daemon could not confirm which run of the VM to power off.") : error), true);
            return;
        }
        m_client.request(QStringLiteral("compartment-force-stop %1 %2 %3").arg(id, instance, execution), [this, id, instance, name](const QJsonObject &reply, const QString &err) {
            const QString type = reply.value(QStringLiteral("type")).toString();
            if (!err.isEmpty()) {
                setResultFor(id, QStringLiteral("Couldn't force stop %1: %2").arg(name, err), true);
            } else if (type == QLatin1String("completed")) {
                PendingShutdown pending;
                pending.instanceId = instance;
                pending.name = name;
                pending.forced = true;
                pending.since.start();
                m_shutdowns.insert(id, pending);
                setResultFor(id, QStringLiteral("%1: Power off requested").arg(name), false);
                m_model.setFeedback(id, instance, QStringLiteral("Power off requested"));
            } else {
                setResultFor(id, QStringLiteral("Couldn't force stop %1: %2").arg(name, reasonWithoutLead(reply.value(QStringLiteral("reason")).toString(QStringLiteral("The daemon refused the request.")))), true);
            }
            refresh();
        }, 35000);
    });
}

/// "Libvirt could not start the VM: UNIX socket path too long." reads better after "Couldn't start X:" without its lead.
QString ContainersController::reasonWithoutLead(const QString &reason)
{
    static const QRegularExpression lead(QStringLiteral("^Libvirt could not [a-z-]+ the (enrolled |selected )?VM: "));
    static const QRegularExpression refreshTail(QStringLiteral("\\s*Refresh (its|the) [a-z ]+\\.$"));
    QString text = reason;
    text.remove(lead);
    // "Refresh its status." is not something a person can act on from here.
    text.remove(refreshTail);
    return text;
}

QString ContainersController::plainClause(const QString &raw)
{
    const QString trimmed = raw.trimmed();
    if (trimmed.isEmpty()) {
        return QString();
    }
    // OniiDroid's FailureText rule: the full text goes to the log; the screen gets a plain clause. Words written for a person
    // (one short sentence with no class names, paths or IDs) are shown as they are; anything else becomes the generic clause.
    qWarning().noquote() << "lavender-containers:" << trimmed;
    static const QString generic = QStringLiteral("something went wrong (the details are in the log)");
    const QStringList lines = trimmed.split(QLatin1Char('\n'), Qt::SkipEmptyParts);
    if (lines.size() != 1) {
        return generic;
    }
    QString clause = lines.first().trimmed();
    static const QRegularExpression technical(QStringLiteral("(Exception|Error:|Traceback|\\bat [A-Za-z0-9_.$]+\\(|\\.kt:|\\.py|/[A-Za-z0-9_.-]+/|[0-9a-f]{12,}|0x[0-9a-f]+)"));
    if (clause.size() > 160 || technical.match(clause).hasMatch()) {
        return generic;
    }
    if (!clause.endsWith(QLatin1Char('.')) && !clause.endsWith(QLatin1Char('!')) && !clause.endsWith(QLatin1Char('?'))) {
        clause += QLatin1Char('.');
    }
    return clause;
}

void ContainersController::deleteContainer(const QString &id, const QString &typedName)
{
    const QJsonObject item = m_model.workload(id);
    if (item.isEmpty()) {
        setResult(QStringLiteral("That workload is no longer in the list."), true);
        return;
    }
    const QString name = item.value(QStringLiteral("name")).toString(id);
    const QString kind = item.value(QStringLiteral("kind")).toString();
    if (LibvirtKinds::isVm(kind)) {
        setResult(QStringLiteral("%1 is a virtual machine. It can be taken out of the list, and its disks are kept; deleting them is not available here.").arg(name), true);
        return;
    }
    if (typedName != name) {
        setResult(QStringLiteral("%1 was not deleted: type its name exactly to confirm.").arg(name), true);
        return;
    }
    const QString instance = item.value(QStringLiteral("instanceId")).toString();
    setResult(QStringLiteral("Deleting %1\u2026").arg(name), false);
    runAgent({QStringLiteral("container-delete"), id, kind, instance}, [this, id, instance, name](const QJsonObject &reply, const QString &errorText, bool) {
        if (reply.contains(QStringLiteral("containerId"))) {
            reloadAndVerify(id, instance, [this, name](const QString &status, const QString &text) {
                if (status == QLatin1String("ok")) {
                    setResult(QStringLiteral("%1 was deleted. Folders shared with it were not touched.").arg(name), false);
                } else {
                    setResult(QStringLiteral("%1 was deleted but the daemon still lists it: %2").arg(name, text), true);
                }
                refresh();
            }, false);
            return;
        }
        QStringList reasons;
        for (const QJsonValue &value : reply.value(QStringLiteral("reasons")).toArray()) {
            reasons << value.toString();
        }
        if (reasons.isEmpty()) {
            reasons << reply.value(QStringLiteral("reason")).toString(errorText.isEmpty() ? QStringLiteral("The container agent did not say why.") : errorText);
        }
        if (reply.value(QStringLiteral("removed")).toBool()) {
            setResult(QStringLiteral("%1 is deleted but is still in the list: %2").arg(name, reasons.join(QLatin1Char(' '))), true);
        } else {
            setResult(QStringLiteral("%1 was not deleted: %2").arg(name, reasons.join(QLatin1Char(' '))), true);
        }
        refresh();
    });
}

void ContainersController::deleteVm(const QString &id, bool deleteDisks, const QString &typedName)
{
    const QJsonObject item = m_model.workload(id);
    if (item.isEmpty()) {
        setResult(QStringLiteral("That workload is no longer in the list."), true);
        return;
    }
    const QString name = item.value(QStringLiteral("name")).toString(id);
    if (!LibvirtKinds::isVm(item.value(QStringLiteral("kind")).toString())) {
        setResult(QStringLiteral("Couldn't delete %1: it is not a virtual machine.").arg(name), true);
        return;
    }
    // Keeping the disks is the default; deleting them is a separate act that needs the name typed.
    if (deleteDisks && typedName != name) {
        setResult(QStringLiteral("Couldn't delete %1 and its disks: type its name exactly to confirm.").arg(name), true);
        return;
    }
    const QString instance = item.value(QStringLiteral("instanceId")).toString();
    setResult(QStringLiteral("Deleting %1\u2026").arg(name), false);
    QStringList arguments{QStringLiteral("vm-delete"), id, instance};
    if (deleteDisks) {
        arguments << QStringLiteral("--delete-disks");
    }
    runAgent(arguments, [this, id, instance, name](const QJsonObject &reply, const QString &errorText, bool) {
        if (reply.contains(QStringLiteral("keptDisks"))) {
            const int deleted = reply.value(QStringLiteral("deletedDisks")).toArray().size();
            const int kept = reply.value(QStringLiteral("keptDisks")).toArray().size();
            reloadAndVerify(id, instance, [this, name, deleted, kept](const QString &status, const QString &text) {
                if (status == QLatin1String("ok")) {
                    QString line = QStringLiteral("Deleted %1").arg(name);
                    line += deleted > 0 ? QStringLiteral(" and %1 disk file%2").arg(deleted).arg(deleted == 1 ? QString() : QStringLiteral("s")) : QString();
                    line += kept > 0 ? QStringLiteral(". %1 disk file%2 kept").arg(kept).arg(kept == 1 ? QString() : QStringLiteral("s")) : QString();
                    setResult(line, false);
                } else {
                    setResult(QStringLiteral("%1 is deleted but the daemon still lists it: %2").arg(name, text), true);
                }
                refresh();
            }, false);
            return;
        }
        QStringList reasons;
        for (const QJsonValue &value : reply.value(QStringLiteral("reasons")).toArray()) {
            reasons << value.toString();
        }
        if (reasons.isEmpty()) {
            reasons << reply.value(QStringLiteral("reason")).toString(errorText.isEmpty() ? QStringLiteral("the container agent did not say why.") : errorText);
        }
        if (reply.value(QStringLiteral("removed")).toBool()) {
            setResult(QStringLiteral("%1 is deleted but is still in the list: %2").arg(name, reasons.join(QLatin1Char(' '))), true);
        } else {
            setResult(QStringLiteral("Couldn't delete %1: %2").arg(name, reasons.join(QLatin1Char(' '))), true);
        }
        refresh();
    });
}

bool ContainersController::listed(const QString &instance, const QString &kind) const
{
    // Integrated containers and ordinary Podman entries can refer to the same runtime. A libvirt domain is its UUID on its
    // own connection: the same UUID on the session and on the system daemon are two different VMs, never one listing.
    const auto family = [](const QString &k) { return LibvirtKinds::isVm(k) ? k : QStringLiteral("PODMAN"); };
    for (int row = 0; row < m_model.count(); ++row) {
        const QModelIndex index = m_model.index(row);
        if (m_model.data(index, WorkloadModel::InstanceIdRole).toString() != instance) continue;
        if (kind.isEmpty() || family(m_model.data(index, WorkloadModel::KindRole).toString()) == family(kind)) return true;
    }
    return false;
}

void ContainersController::showEnrollment(const QString &stage, const QString &message, const QVariantList &choices)
{
    m_enrollment = {{QStringLiteral("stage"), stage}, {QStringLiteral("message"), message},
                    {QStringLiteral("backend"), m_backend}, {QStringLiteral("choices"), choices},
                    {QStringLiteral("busy"), stage == "loading" || stage == "saving" || stage == "reloading"}};
    Q_EMIT enrollmentChanged();
}

void ContainersController::discoverExisting(const QString &backend)
{
    if (!connected() || m_enrollment.value("busy").toBool() || !m_pendingInstance.isEmpty())
        return;
    m_backend = backend;
    const bool podman = backend == "ROOTLESS_PODMAN";
    if (!podman && !LibvirtKinds::isVm(backend)) {
        showEnrollment("error", QStringLiteral("Unsupported provider. Choose rootless Podman, a libvirt user session or the libvirt system connection."));
        return;
    }
    showEnrollment("loading", QStringLiteral("Looking for existing environments…"));
    runAgent({"discover", backend}, [this, backend, podman](const QJsonObject &reply, const QString &error, bool ok) {
        if (!ok) {
            // Denied access is reported as denied access; the system connection is never swapped for the session one.
            showEnrollment("error", QStringLiteral("Discovery failed. ") + (error.isEmpty() ? QStringLiteral("Check provider availability and access.") : error)
                                        + (LibvirtKinds::isSystem(backend) ? QStringLiteral(" Nothing was listed from the user session instead.") : QString()));
            return;
        }
        if (reply.value("backend").toString() != backend || !reply.value("workloads").isArray()) {
            showEnrollment("error", QStringLiteral("The agent returned an incompatible discovery result."));
            return;
        }
        const QRegularExpression valid(podman ? QStringLiteral("^[a-f0-9]{64}$")
                                             : QStringLiteral("^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$"));
        QVariantList choices;
        QSet<QString> seen;
        for (const auto &value : reply.value("workloads").toArray()) {
            const auto item = value.toObject();
            const auto instance = item.value("instanceId").toString();
            const auto name = item.value("name").toString();
            if (!valid.match(instance).hasMatch() || name.trimmed().isEmpty() || name.size() > 128) {
                showEnrollment("error", QStringLiteral("The provider returned an invalid environment."));
                return;
            }
            if (!item.value("enrolledCompartmentId").toString().isEmpty() || listed(instance, podman ? QStringLiteral("ROOTLESS_PODMAN") : backend) || seen.contains(instance))
                continue;
            seen.insert(instance);
            const auto base = compartmentIdFor(name);
            QString id = base;
            for (int n = 2; !m_model.workload(id).isEmpty(); ++n)
                id = base.left(52) + "-" + QString::number(n);
            const auto kind = podman && item.value("manager").toString() == QStringLiteral("distrobox")
                ? QStringLiteral("INTEGRATED_CONTAINER") : backend;
            choices.append(QVariantMap{{"name", name}, {"instance", instance}, {"id", id}, {"backend", kind}});
        }
        QString message = choices.isEmpty() ? QStringLiteral("No unenrolled environments found.")
                                            : QStringLiteral("Enrollment adds an inventory entry and leaves the runtime unchanged.");
        if (reply.value("truncated").toBool())
            message += QStringLiteral(" Only the first 128 results were checked.");
        showEnrollment("ready", message, choices);
    });
}

void ContainersController::enrollExisting(const QString &instance)
{
    if (!connected() || m_enrollment.value("stage").toString() != "ready" || m_creating)
        return;
    const auto choices = m_enrollment.value("choices").toList();
    for (const auto &choice : choices) {
        const auto item = choice.toMap();
        if (item.value("instance").toString() != instance)
            continue;
        const auto id = item.value("id").toString();
        if (listed(instance, item.value("backend").toString()) || !m_model.workload(id).isEmpty()) {
            showEnrollment("error", QStringLiteral("The inventory changed. Search again before enrolling."));
            return;
        }
        showEnrollment("saving", QStringLiteral("Verifying and enrolling…"));
        runAgent({"enroll", id, item.value("name").toString(), item.value("backend").toString(), instance},
                 [this, id, instance](const QJsonObject &reply, const QString &error, bool ok) {
            if (!ok) {
                showEnrollment("error", QStringLiteral("Enrollment failed. Search again. ") + error);
                return;
            }
            m_pendingId = id;
            m_pendingInstance = instance;
            if (reply.value("compartmentId").toString() != id || reply.value("instanceId").toString() != instance) {
                showEnrollment("reloadFailed", QStringLiteral("Enrollment unconfirmed. Reload to check the inventory."));
                return;
            }
            retryInventoryReload();
        });
        return;
    }
}

void ContainersController::retryInventoryReload()
{
    if (m_pendingInstance.isEmpty() || m_enrollment.value("stage").toString() == "reloading")
        return;
    showEnrollment("reloading", QStringLiteral("Reloading the inventory…"));
    reloadAndVerify(m_pendingId, m_pendingInstance, [this](const QString &status, const QString &reason) {
        if (status != "ok") {
            showEnrollment("reloadFailed", QStringLiteral("Could not verify the inventory. ") + reason);
            return;
        }
        m_pendingInstance.clear();
        setResult(QStringLiteral("Enrolled %1.").arg(m_pendingId), false);
        showEnrollment("done", {});
        refresh();
    });
}
