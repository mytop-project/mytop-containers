#pragma once

#include "DaemonClient.h"
#include "WorkloadFilter.h"
#include "WorkloadModel.h"

#include <QObject>
#include <QElapsedTimer>
#include <QHash>
#include <QProcess>
#include <QTimer>
#include <functional>
#include <QVariantMap>

/// What the applet and the settings module share: workloads, actions, events as notifications, isolation, spec checks.
/// Everything shown is what the daemon said; this class adds no claims of its own.
class ContainersController : public QObject
{
    Q_OBJECT
    Q_PROPERTY(WorkloadModel *model READ model CONSTANT)
    /// The same workloads, narrowed by a search and arranged in groups; the list shows this.
    Q_PROPERTY(WorkloadFilter *filteredModel READ filteredModel CONSTANT)
    Q_PROPERTY(bool connected READ connected NOTIFY connectedChanged)
    Q_PROPERTY(QString error READ error NOTIFY errorChanged)
    Q_PROPERTY(int runningCount READ runningCount NOTIFY runningCountChanged)
    Q_PROPERTY(QString socketPath READ socketPath WRITE setSocketPath NOTIFY socketPathChanged)
    Q_PROPERTY(int pollIntervalMs READ pollIntervalMs WRITE setPollIntervalMs NOTIFY pollIntervalChanged)
    Q_PROPERTY(bool serviceDown READ serviceDown NOTIFY errorChanged)
    Q_PROPERTY(QString lastResult READ lastResult NOTIFY lastResultChanged)
    Q_PROPERTY(bool lastResultIsError READ lastResultIsError NOTIFY lastResultChanged)
    /// What the result line can offer next: "forceStop" (with `lastResultWorkload`), or empty.
    Q_PROPERTY(QString lastResultAction READ lastResultAction NOTIFY lastResultChanged)
    Q_PROPERTY(QString lastResultWorkload READ lastResultWorkload NOTIFY lastResultChanged)
    /// The exact reason behind the line, for a Details toggle; empty when the line already says it all.
    Q_PROPERTY(QString lastResultDetail READ lastResultDetail NOTIFY lastResultChanged)
    /// The workload whose Force stop question the list should open (set from the result line's button).
    Q_PROPERTY(QString forceStopAsked READ forceStopAsked NOTIFY forceStopAskedChanged)
    Q_PROPERTY(QString viewerCommand READ viewerCommand WRITE setViewerCommand NOTIFY viewerCommandChanged)
    /// The terminal program to open a container shell with. Empty means the first of konsole, foot, kitty, alacritty, xterm found.
    Q_PROPERTY(QString terminalCommand READ terminalCommand WRITE setTerminalCommand NOTIFY terminalCommandChanged)
    /// Folders searched for exported application entries. Empty means the desktop's own application folders.
    Q_PROPERTY(QStringList applicationDirs READ applicationDirs WRITE setApplicationDirs NOTIFY applicationDirsChanged)
    Q_PROPERTY(QVariantMap creation READ creation NOTIFY creationChanged)
    Q_PROPERTY(int shutdownTimeoutMs READ shutdownTimeoutMs WRITE setShutdownTimeoutMs NOTIFY shutdownTimeoutChanged)
    Q_PROPERTY(QVariantMap capabilities READ capabilities NOTIFY capabilitiesChanged)
    Q_PROPERTY(bool creating READ creating NOTIFY creatingChanged)
    Q_PROPERTY(QString agentCommand READ agentCommand WRITE setAgentCommand NOTIFY agentCommandChanged)
    Q_PROPERTY(QVariantMap isolation READ isolation NOTIFY isolationChanged)
    Q_PROPERTY(QVariantMap resourceObservation READ resourceObservation NOTIFY resourceObservationChanged)
    Q_PROPERTY(QVariantMap vmConfiguration READ vmConfiguration NOTIFY vmConfigurationChanged)
    /// The daemon's provider-neutral environment object and what this program may do with it (tracker #1037, J5).
    Q_PROPERTY(QVariantMap environment READ environment NOTIFY environmentChanged)
    Q_PROPERTY(QVariantMap environmentCapabilities READ environmentCapabilities NOTIFY environmentChanged)
    /// Images already on this computer, as {reference, size}: what the person's own Podman holds. Read only.
    Q_PROPERTY(QVariantList localImages READ localImages NOTIFY localImagesChanged)
    /// The Podman command to ask; empty means the one on the path. Settable so a test can stand in for it.
    Q_PROPERTY(QString imageCommand READ imageCommand WRITE setImageCommand NOTIFY imageCommandChanged)
    Q_PROPERTY(QVariantMap validation READ validation NOTIFY validationChanged)
    Q_PROPERTY(QVariantMap enrollment READ enrollment NOTIFY enrollmentChanged)
    /// The service's `providers` report (tracker #1008 9.2, #994 3.1): {loaded, supported, providers: [records], error}.
    /// `supported` is false when this version of the service has no such operation.
    Q_PROPERTY(QVariantMap providers READ providers NOTIFY providersChanged)
    /// The global UI mode (tracker #1016 section 2): "simple" (default), "intermediate" or "advanced". Stored as `ui/mode` in the
    /// Environment Manager's settings, so the window and the Settings module share it. It changes what is shown and asked,
    /// never an environment.
    Q_PROPERTY(QString uiMode READ uiMode WRITE setUiMode NOTIFY uiModeChanged)
    /// The base images the plan contract lists: [{id, name, note, ref, os, family, isDefault}].
    Q_PROPERTY(QVariantList imageCatalog READ imageCatalog CONSTANT)
    /// What the size presets keep back for this computer: {threads, memoryPercent, memoryMinMiB, diskGiB}.
    Q_PROPERTY(QVariantMap hostReserve READ hostReserve CONSTANT)
public:
    QString uiMode() const;
    void setUiMode(const QString &mode);
    /// The decision flow's questions (tracker #1016 section 3): [{id, key, text, multi, choices: [{id, label, help}]}].
    Q_INVOKABLE QVariantList planQuestions() const;
    /// The providers the plan contract knows: [{id, name, family, isolation, isolationLabel}].
    Q_INVOKABLE QVariantList planProviders() const;
    Q_INVOKABLE QVariantMap directCreationAnswers(const QString &providerId) const;
    /// Plans a new environment from `request` ({answers, provider, preset, resources: {cpu, memoryMiB, diskGiB}, name})
    /// against what the service reported and this computer's size. Returns the plan as data, with `visible`: the
    /// questions each UI mode shows. The same request gives the same plan in every mode.
    Q_INVOKABLE QVariantMap plan(const QVariantMap &request) const;
    /// Read-only, feature-specific host requirements and package suggestions for this plan.
    Q_INVOKABLE QVariantMap stackReadiness(const QVariantMap &plan, const QString &family, bool full, bool seed) const;
    /// Creates what a ready plan describes, through the same operations as the forms. `input` holds what the plan does not:
    /// {name, image, installer, folders: [{path, readOnly}]}. Returns an empty string, or why nothing was sent.
    Q_INVOKABLE QString createFromPlan(const QVariantMap &request, const QVariantMap &input);
    /// The panels an environment of this kind has in a UI mode (tracker #1016 section 5), in order:
    /// [{id, title, available, missing: [capabilities], provider, providerName}].
    Q_INVOKABLE QVariantList panelsFor(const QString &kind, const QString &mode) const;
    QVariantList imageCatalog() const;
    QVariantMap hostReserve() const;
    QVariantMap enrollment() const { return m_enrollment; }
    Q_INVOKABLE void discoverExisting(const QString &backend);
    Q_INVOKABLE void enrollExisting(const QString &instance);
    Q_INVOKABLE void retryInventoryReload();
    explicit ContainersController(QObject *parent = nullptr);

    WorkloadModel *model() const;
    WorkloadFilter *filteredModel() const;
    bool connected() const;
    QString error() const;
    int runningCount() const;
    QString socketPath() const;
    void setSocketPath(const QString &path);
    int pollIntervalMs() const;
    void setPollIntervalMs(int interval);
    bool serviceDown() const;
    QString lastResult() const;
    bool lastResultIsError() const;
    QString lastResultAction() const;
    QString lastResultWorkload() const;
    QString lastResultDetail() const;
    QString forceStopAsked() const;
    Q_INVOKABLE void askForceStop();
    Q_INVOKABLE void clearForceStopAsked();
    /// The viewer helper to run. Empty means `mytop-view-compartment` from PATH.
    QString viewerCommand() const;
    void setViewerCommand(const QString &command);
    QString terminalCommand() const { return m_terminalCommand; }
    void setTerminalCommand(const QString &command);
    QStringList applicationDirs() const { return m_applicationDirs; }
    void setApplicationDirs(const QStringList &dirs);
    /// Open a shell in a running container, in a terminal window of its own.
    Q_INVOKABLE void boxAction(const QString &id, const QString &instance, const QString &operation, const QString &file);
    Q_INVOKABLE void openTerminal(const QString &id);
    /// Applications `distrobox-export` put in the desktop menu for this container: a list of {name, file}.
    Q_INVOKABLE QVariantList exportedAppsFor(const QString &id) const;
    QVariantMap creation() const;
    int shutdownTimeoutMs() const;
    void setShutdownTimeoutMs(int timeout);
    QVariantMap capabilities() const;
    bool creating() const;
    /// The daemon's command line tool. Empty means `rainbow-virtd` from PATH.
    QString agentCommand() const;
    void setAgentCommand(const QString &command);
    /// A compartment ID the daemon accepts, made from a container name.
    static QString compartmentIdFor(const QString &name);
    QVariantMap isolation() const;
    QVariantMap validation() const;

    Q_INVOKABLE void startPolling();
    Q_INVOKABLE void stopPolling();
    Q_INVOKABLE void refresh();
    /// action is one of start, stop, pause, resume. Refused here when the last snapshot did not offer it.
    Q_INVOKABLE void perform(const QString &id, const QString &action);
    /// which is display or console. Only a running virtual machine has either; the reason is reported when it cannot open.
    Q_INVOKABLE void openViewer(const QString &id, const QString &which);
    /// Validates the spec with the daemon, then runs its own `integrated-create` and reloads the inventory. Result in lastResult.
    Q_INVOKABLE void createContainer(const QString &name, const QString &specJson);
    /// A separate computer. Definition, enrollment and the inventory refresh are reported as three outcomes in `creation`.
    Q_INVOKABLE void createVm(const QString &name, const QString &specJson);
    /// After a definition that was not enrolled or not reloaded: repeats only the failed steps for the SAME VM. Never defines again.
    Q_INVOKABLE void retryEnrollment();
    /// Where a new VM disk named `name` would be created: under the user's data directory, never a system path.
    Q_INVOKABLE QString defaultDiskPath(const QString &name) const;
    /// What this host can run, from the daemon's own probes (host-capabilities and libvirt-capabilities), for the VM form.
    Q_INVOKABLE void loadCapabilities();
    /// What was asked of one environment from this window and what came of it, newest first (kept for this run, at most 200 lines).
    Q_INVOKABLE QVariantList activityFor(const QString &id) const;
    /// Every line of that activity across all environments, newest first, each with `workloadId`, `name`, `time`, `text`, `isError`.
    Q_INVOKABLE QVariantList activity() const;
    /// The window's status bar counts: {total, running, paused, stopped, attention}. "attention" is an environment whose state
    /// the daemon could not tell or reported as failed; "stopped" is every other state that is not running or paused.
    Q_INVOKABLE QVariantMap stateCounts() const;
    /// Puts text on the clipboard (Copy Name, Copy Id).
    Q_INVOKABLE void copyText(const QString &text) const;
    QVariantMap providers() const { return m_providers; }
    /// Asks the service for its providers report.
    Q_INVOKABLE void loadProviders();
    /// Creates a Distrobox box with Distrobox itself through the service (`distrobox-create`, tracker #994 3.4) and enrolls it.
    /// It shares the person's home folder, as Distrobox does.
    Q_INVOKABLE void createDistrobox(const QString &name, const QString &image, bool acceptUnverified = false);
    /// Opens the Environment Manager window with these arguments (`--page`, `--environment`, ...); an open one takes them over.
    Q_INVOKABLE void openManager(const QStringList &arguments);
    /// The manager program to run; empty means `rainbow-environment-manager` from PATH. Settable for tests.
    Q_PROPERTY(QString managerCommand MEMBER m_managerCommand NOTIFY managerCommandChanged)
    /// One line for the status bar: how many environments there are and how many are in each state the daemon reported.
    Q_INVOKABLE QString stateSummary() const;
    /// How many environments each provider holds: a list of {kind, label, count}.
    Q_INVOKABLE QVariantList providerSummary() const;
    /// Takes the workload out of the daemon's list. Never deletes the VM, its disks or the container.
    Q_INVOKABLE void unenroll(const QString &id);
    /// Powers a VM off without the guest's help. The caller confirms first; this is a separate action from Stop.
    /// Deletes a stopped container and unlists it. `typedName` must equal the container's name: a separate, named confirmation.
    /// Never available for a VM: removing a VM keeps its disks.
    Q_INVOKABLE void deleteContainer(const QString &id, const QString &typedName);
    /// The failure-text rule: one plain clause for the screen, the full text goes to the log.
    static QString plainClause(const QString &raw);
    static QString reasonWithoutLead(const QString &reason);
    /// Deletes a stopped VM from libvirt and the list. Its disks are kept unless `deleteDisks`, which needs the name typed and
    /// only ever removes disk files in the folder this page creates them in.
    Q_INVOKABLE void deleteVm(const QString &id, bool deleteDisks, const QString &typedName);
    Q_INVOKABLE void forceStop(const QString &id);
    Q_INVOKABLE bool fileExists(const QString &path) const;
    /// Free space in GiB where `path` would be written (its nearest existing folder); -1 when unknown.
    Q_INVOKABLE double freeDiskGiB(const QString &path) const;
    Q_INVOKABLE QString runtimeDir() const;
    /// Whether a workload with this name, or the compartment ID made from it, is already in the list.
    Q_INVOKABLE bool nameTaken(const QString &name) const;
    Q_INVOKABLE void loadIsolation(const QString &id);
    Q_INVOKABLE void loadResourceObservation(const QString &id);
    QVariantMap resourceObservation() const { return m_resourceObservation; }
    Q_INVOKABLE void loadVmConfiguration(const QString &id);
    /// Asks for `environment ID` and `capabilities ID`; the answers arrive in environment and environmentCapabilities.
    Q_INVOKABLE void loadEnvironment(const QString &id);
    /// Changes one person-set field (label, tags, notes, description, autostart, backup) and reads the environment again.
    Q_INVOKABLE void setEnvironmentField(const QString &id, const QString &field, const QString &value);
    /// Several fields, one after another (the service takes one inventory change at a time), then reads it again.
    Q_INVOKABLE void setEnvironmentFields(const QString &id, const QVariantList &changes);
    QVariantMap environment() const { return m_environment; }
    QVariantMap environmentCapabilities() const { return m_environmentCapabilities; }
    QVariantMap vmConfiguration() const { return m_vmConfiguration; }
    /// Reads the images in the user's rootless Podman (`podman images`). It only reads; with no Podman the list stays empty.
    Q_INVOKABLE void loadLocalImages();
    QVariantList localImages() const { return m_localImages; }
    QString imageCommand() const { return m_imageCommand; }
    void setImageCommand(const QString &command);
    /// Writes the spec where the daemon reads staged specs, then asks the daemon to validate it. kind is vm or container.
    Q_INVOKABLE bool validateSpec(const QString &kind, const QString &name, const QString &specJson);

Q_SIGNALS:
    void boxResult(const QString &id, const QString &instance, const QString &operation, const QString &error, const QVariantList &apps);
    void localImagesChanged();
    void imageCommandChanged();
    void enrollmentChanged();
    void connectedChanged();
    void errorChanged();
    void runningCountChanged();
    void socketPathChanged();
    void pollIntervalChanged();
    void isolationChanged();
    void resourceObservationChanged();
    void vmConfigurationChanged();
    void environmentChanged();
    void lastResultChanged();
    void forceStopAskedChanged();
    void creatingChanged();
    void creationChanged();
    void capabilitiesChanged();
    void activityChanged();
    void providersChanged();
    void managerCommandChanged();
    void shutdownTimeoutChanged();
    void agentCommandChanged();
    void viewerCommandChanged();
    void terminalCommandChanged();
    void applicationDirsChanged();
    void validationChanged();
    void notification(const QString &title, const QString &body, bool isError);
    void uiModeChanged();

private:
    /// The daemon refused a change from this program: open the Environment Manager window on that environment.
    void handOffToManager(const QString &command);
    void logActivity(const QString &id, const QString &text, bool isError);
    /// Opens a terminal running `argv`, in its own user scope when the session's user manager answers (tracker #994 3.3).
    void launchInTerminal(const QString &name, const QStringList &argv);
    /// The pre-`compartment-enter` path: `podman exec` into a running container.
    void openTerminalLocally(const QString &id);
    QVariantMap m_providers;
    QString m_managerCommand;
    void setResultFor(const QString &id, const QString &text, bool isError);
    void setConnected(bool connected, const QString &error);
    bool startValidation(const QString &kind, const QString &name, const QString &specJson, std::function<void(bool)> done);
    using AgentDone = std::function<void(const QJsonObject &reply, const QString &errorText, bool ok)>;
    QString agentPath() const;
    void runAgent(const QStringList &arguments, AgentDone done);
    /// status is ok, rejected, missing or error.
    void reloadAndVerify(const QString &id, const QString &instanceId, std::function<void(const QString &status, const QString &text)> done, bool expectPresent = true);
    void finishCapabilities();
    void startVmDefinition(const QString &name);
    void enrollAndReload();
    void updateCreation(const QVariantMap &changes);
    void saveCreation() const;
    static QString stateFile();
    struct PendingShutdown {
        QString instanceId;
        QString name;
        bool forced = false;
        QElapsedTimer since;
    };
    void evaluateShutdowns();
    void setResult(const QString &text, bool isError);
    void setResultWithAction(const QString &text, const QString &detail, const QString &action, const QString &workload);
    void handleEvents(const QJsonArray &events);
    static QString stagingDirectory();

    /// Whether this runtime is already in the list. A kind makes it exact: a libvirt UUID on the session and the same UUID
    /// on the system daemon are different VMs. An empty kind matches any entry with that instance ID.
    bool listed(const QString &instance, const QString &kind = QString()) const;
    void showEnrollment(const QString &stage, const QString &message, const QVariantList &choices = {});
    QVariantMap m_enrollment;
    QString m_backend;
    QString m_pendingId;
    QString m_pendingInstance;
    DaemonClient m_client;
    WorkloadModel m_model;
    WorkloadFilter m_filter;
    QString m_isolationFor;
    QVariantList m_localImages;
    QString m_imageCommand;
    QTimer m_timer;
    bool m_connected = false;
    bool m_refreshing = false;
    QString m_error;
    qint64 m_cursor = -1;
    int m_running = 0;
    QString m_lastResult;
    bool m_lastResultIsError = false;
    QString m_lastAction;
    QString m_lastWorkload;
    QString m_lastDetail;
    QString m_forceStopAsked;
    QString m_viewerCommand;
    QString m_terminalCommand;
    QStringList m_applicationDirs;
    QString m_agentCommand;
    bool m_creating = false;
    QVariantMap m_creation;
    QString m_lastSpec;
    QVariantMap m_capabilities;
    QVariantList m_activity;
    QVariantMap m_hostCaps;
    QVariantMap m_libvirtCaps;
    int m_capsPending = 0;
    int m_shutdownTimeoutMs = 90000;
    QHash<QString, PendingShutdown> m_shutdowns;
    QVariantMap m_isolation;
    QVariantMap m_resourceObservation;
    quint64 m_resourceObservationRequest = 0;
    QVariantMap m_vmConfiguration;
    QVariantMap m_environment;
    QVariantMap m_environmentCapabilities;
    quint64 m_environmentRequest = 0;
    quint64 m_vmConfigurationRequest = 0;
    QVariantMap m_validation;
};
