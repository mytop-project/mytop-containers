// rainbow-environment-plan: the shared, typed model behind the Environment Manager's Create flow, resources and
// panels (tracker #1016 section 6). Qt Core only. The contract (questions, provider descriptors, OS requirements,
// images, fields, panels, error codes) is data in contract/, and every implementation must pass contract/vectors/.
// The public API is listed in api/rainbow-environment-plan.public-api.txt; change both together.
#pragma once

#include <QJsonArray>
#include <QJsonObject>
#include <QJsonValue>
#include <QList>
#include <QMap>
#include <QSet>
#include <QString>
#include <QStringList>
#include <optional>

namespace RainbowPlan {

enum class UiMode { Simple, Intermediate, Advanced };
QString uiModeName(UiMode mode);
std::optional<UiMode> uiModeFromName(const QString &name);

struct Implication {
    QString key;
    QJsonValue value;
    QString reason;
};

struct Choice {
    QString id;
    QString label;
    QString help;
    QString need; // completes "Nothing on this computer can ..."
    QList<Implication> implies;
};

struct Question {
    QString id;
    QString key;
    QString text;
    bool multi = false;
    bool ordered = false; // choices go from least to most access
    QList<Choice> choices;
    const Choice *choice(const QString &id) const;
    int rank(const QString &choiceId) const; // index in choices, or -1
};

struct Field {
    QString id;
    QString label;
    QString type;
    QString unit;
    QString pattern;
    QString limit; // the provider limit this field sets: cpu, memory, disk
    QString appliesAt; // now, next-start, create
    QStringList choices;
    QStringList modes;
    QJsonValue defaultValue;
    double min = 0;
    double step = 1;
};

struct Panel {
    QString id;
    QString title;
    QStringList needs; // each entry is one capability, or several joined by | of which one is enough
    QStringList modes;
};

struct PanelState {
    Panel panel;
    bool available = false;
    QStringList missing;
};

struct ProviderDescriptor {
    QString id;
    QString name;
    QString family; // container, vm
    QString isolation; // integrated, contained, separate-computer
    QString create; // integrated-create, vm, distrobox-create
    QStringList workloads, os, display, files, network, devices, persistence, panels;
    QJsonObject alwaysGrants;
    QMap<QString, bool> limits; // cpu, memory, disk
    QMap<QString, QStringList> needsEvidence; // "key:value" -> evidence ids
    QMap<QString, QString> warnWithout; // evidence id -> warning code
    QMap<QString, QString> refuses; // "key:value" -> error code: asked for, it is refused outright with that reason
    QStringList supported(const QString &key) const;
};

struct ImageEntry {
    QString id, name, note, ref, os, family;
    bool isDefault = false;
};

struct Resources {
    int cpu = 0;
    qint64 memoryMiB = 0;
    qint64 diskGiB = 0;
    bool operator==(const Resources &o) const { return cpu == o.cpu && memoryMiB == o.memoryMiB && diskGiB == o.diskGiB; }
    QJsonObject toJson() const;
    static Resources fromJson(const QJsonObject &object);
};

struct OsRequirement {
    QString family, os;
    Resources minimum, recommended;
};

struct HostResources {
    int threads = 0;
    qint64 memoryMiB = 0;
    qint64 diskFreeGiB = 0;
    bool known() const { return threads > 0 && memoryMiB > 0; }
    // Reads this computer: ideal thread count, MemTotal, and the free space of the file system holding `path`.
    static HostResources detect(const QString &path);
    static HostResources fromJson(const QJsonObject &object);
};

struct ProviderStatus {
    QString id;
    QString status; // AVAILABLE, NOT_INSTALLED, UNREACHABLE, UNSUPPORTED_HERE
    QString reason;
};

// What this computer offers: the service's providers report, its host probe, and the host's size.
struct Capabilities {
    QMap<QString, ProviderStatus> providers;
    QSet<QString> evidence; // capabilities the host probe observed as AVAILABLE
    HostResources host;
    // providersReply is the `providers` op's reply ({"type":"report","providers":[...]}); hostReply is the
    // `host-capabilities` op's reply ({"type":"report","report":{"evidence":[...]}}). Either may be empty.
    static Capabilities fromReplies(const QJsonObject &providersReply, const QJsonObject &hostReply, const HostResources &host);
};

// A stable code, a translation key, the translated text and the field or question it is about.
struct ValidationResult {
    QString code;
    QString translationKey;
    QString text;
    QString field;
    QJsonObject toJson() const;
};

struct Requirement {
    QString key;
    QJsonValue value;
    QString origin; // answered, inferred
    QString reason; // why, for inferred values
    QString question;
};

struct Candidate {
    QString provider;
    QString isolation;
    bool fits = false;
    QList<ValidationResult> reasons; // why it does not fit
    QJsonObject toJson() const;
};

struct Resolution {
    QString question;
    QString key;
    QJsonValue value;
    QString label;
    QJsonObject toJson() const;
};

// One answer the closest provider cannot meet, and what that provider can do for the same question instead. An alternative is only ever
// offered; it is never applied without the person choosing it, so a requirement is not weakened silently.
struct ConflictChoice {
    QString key;
    QString question;
    QList<ValidationResult> reasons; // why the closest provider cannot do what was asked
    QList<Resolution> alternatives; // what it can do for this question, each judged alone
    QJsonObject toJson() const;
};

struct Conflict {
    ValidationResult problem;
    QStringList blocking; // requirement keys
    QString closest; // the available provider that came nearest, whose candidate reasons say why it does not fit
    QList<Resolution> resolutions; // answers that would resolve it, most specific first, trust last
    QList<ConflictChoice> choices; // every answer the closest provider cannot meet, each with its own alternatives
};

// The answers so far and any manual choices. The same request gives the same plan in every UI mode.
struct Request {
    QJsonObject answers; // requirement key -> choice id (or list of ids for multi questions)
    QString provider; // Advanced: a provider picked by hand
    QString family; // Optional starting kind: container or vm; empty lets the planner choose
    QString preset; // light, medium, heavy; empty means the contract default
    std::optional<Resources> resources; // explicit values; overrides the preset
    QString name;
};

struct Plan {
    int contractVersion = 0;
    QString status; // ready, needs-answers, conflict, invalid
    QMap<QString, Requirement> requirements;
    QStringList ask; // unresolved question ids, in order
    QString provider, providerName, isolation, create, family;
    QString providerOrigin; // planned, answered
    QString reason; // why this provider
    QStringList tie; // providers that tied for the strongest isolation, in name order
    bool tieMatters = false;
    QList<Candidate> candidates;
    QMap<QString, Resources> presets;
    QString preset; // empty when explicit resources were given
    Resources resources;
    QMap<QString, bool> enforced;
    QList<ValidationResult> warnings;
    QList<ValidationResult> errors;
    std::optional<Conflict> conflict;
    QJsonObject toJson() const;
    bool ready() const { return status == QLatin1String("ready"); }
};

// What creating needs beyond the plan.
struct CreateInput {
    QString name;
    QString image; // containers; empty takes the catalog's default for the OS
    struct Folder { QString path; bool readOnly = true; };
    QList<Folder> folders;
    QString videoNode;
    // VMs: the USB device the service's own probe mapped the chosen video node to. It is filled from the probe report,
    // never typed or chosen separately, so a camera is attached only as the device it was observed to be.
    QString videoUsbNode;
    QString usbNode;
    bool initializeShares = false;
    bool installGuestAgent = false;
    bool acceptUnverifiedImage = false;
    QString installer; // VMs: installer image path
    QString diskPath; // VMs: the new disk's path
    QString runtimeDir; // VMs: the PipeWire runtime directory, for sound
    QString bridge = QStringLiteral("virbr0"); // VMs reaching services on this computer
    QString hostArch = QStringLiteral("X86_64");
};

class Contract
{
public:
    // The contract compiled into the library (contract/ as resources).
    static const Contract &builtin();
    // A contract directory holding contract.json and the files it names. Returns nullopt and sets error on failure.
    static std::optional<Contract> load(const QString &directory, QString *error);

    int version() const { return m_version; }
    const QList<Question> &questions() const { return m_questions; }
    const Question *question(const QString &id) const;
    const Question *questionForKey(const QString &key) const;
    const QList<ProviderDescriptor> &providers() const { return m_providers; }
    const ProviderDescriptor *provider(const QString &id) const;
    const QList<Field> &fields() const { return m_fields; }
    const Field *field(const QString &id) const;
    const QList<Panel> &panels() const { return m_panels; }
    const QList<ImageEntry> &images() const { return m_images; }
    std::optional<OsRequirement> osRequirement(const QString &family, const QString &os) const;
    QString evidenceLabel(const QString &id) const;
    QString isolationLabel(const QString &id) const;
    int isolationStrength(const QString &id) const;
    QString trustFloor(const QString &trust) const;
    QStringList errorCodes() const { return m_errorOrder; }
    QString errorTranslationKey(const QString &code) const;
    QString errorSource(const QString &code) const; // the untranslated template
    ValidationResult message(const QString &code, const QStringList &args, const QString &field = QString()) const;
    QStringList presets() const { return m_presets; }
    QString defaultPreset() const { return m_defaultPreset; }
    QJsonObject hostReserve() const { return m_hostReserve; }

private:
    int m_version = 0;
    QList<Question> m_questions;
    QList<ProviderDescriptor> m_providers;
    QList<Field> m_fields;
    QList<Panel> m_panels;
    QList<ImageEntry> m_images;
    QList<OsRequirement> m_os;
    QMap<QString, QString> m_evidence;
    QMap<QString, QPair<QString, int>> m_isolation;
    QMap<QString, QString> m_trustFloor;
    QMap<QString, QPair<QString, QString>> m_errors;
    QStringList m_errorOrder;
    QStringList m_presets;
    QString m_defaultPreset;
    QJsonObject m_hostReserve;
};

class Planner
{
public:
    explicit Planner(const Contract &contract = Contract::builtin());

    Plan plan(const Request &request, const Capabilities &capabilities) const;
    // The questions a mode shows for this plan: Simple only the unresolved ones; Intermediate every question, with
    // inferred answers editable; Advanced also the provider. "provider" appears when a tie needs a choice.
    QStringList visibleQuestions(const Plan &plan, UiMode mode) const;
    QList<PanelState> panels(const QString &provider, UiMode mode) const;
    // The create operation for a ready plan: {"op": "integrated-create"|"vm"|"distrobox-create", "name", "spec"|"image"}.
    // Returns an empty object and sets error for a plan that is not ready.
    QJsonObject createRequest(const Plan &plan, const CreateInput &input, QString *error) const;
    bool validName(const QString &name) const;

private:
    struct Evaluation;
    Evaluation evaluate(const ProviderDescriptor &provider, const QMap<QString, Requirement> &requirements, const Capabilities &capabilities) const;
    QMap<QString, Requirement> requirementsFor(const QJsonObject &answers, QList<ValidationResult> *errors) const;
    QString needText(const QString &key, const QJsonValue &value) const;
    const Contract &m_contract;
};

} // namespace RainbowPlan
