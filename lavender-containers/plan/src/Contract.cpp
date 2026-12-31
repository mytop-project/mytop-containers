#include "RainbowEnvironmentPlan.h"

#include <QCoreApplication>
#include <QDir>
#include <QFile>
#include <QJsonDocument>
#include <QStorageInfo>
#include <QThread>

namespace RainbowPlan {

QString uiModeName(UiMode mode)
{
    switch (mode) {
    case UiMode::Simple: return QStringLiteral("simple");
    case UiMode::Intermediate: return QStringLiteral("intermediate");
    case UiMode::Advanced: return QStringLiteral("advanced");
    }
    return QStringLiteral("simple");
}

std::optional<UiMode> uiModeFromName(const QString &name)
{
    if (name == QLatin1String("simple")) return UiMode::Simple;
    if (name == QLatin1String("intermediate")) return UiMode::Intermediate;
    if (name == QLatin1String("advanced")) return UiMode::Advanced;
    return std::nullopt;
}

static QStringList strings(const QJsonValue &value)
{
    QStringList list;
    for (const QJsonValue &item : value.toArray()) list.append(item.toString());
    return list;
}

const Choice *Question::choice(const QString &id) const
{
    for (const Choice &c : choices) if (c.id == id) return &c;
    return nullptr;
}

int Question::rank(const QString &choiceId) const
{
    for (int i = 0; i < choices.size(); ++i) if (choices.at(i).id == choiceId) return i;
    return -1;
}

QStringList ProviderDescriptor::supported(const QString &key) const
{
    if (key == QLatin1String("workload")) return workloads;
    if (key == QLatin1String("os")) return os;
    if (key == QLatin1String("display")) return display;
    if (key == QLatin1String("files")) return files;
    if (key == QLatin1String("network")) return network;
    if (key == QLatin1String("devices")) return devices;
    if (key == QLatin1String("persistence")) return persistence;
    return {};
}

QJsonObject Resources::toJson() const
{
    return {{QStringLiteral("cpu"), cpu}, {QStringLiteral("memoryMiB"), memoryMiB}, {QStringLiteral("diskGiB"), diskGiB}};
}

Resources Resources::fromJson(const QJsonObject &object)
{
    Resources r;
    r.cpu = object.value(QStringLiteral("cpu")).toInt();
    r.memoryMiB = object.value(QStringLiteral("memoryMiB")).toInteger();
    r.diskGiB = object.value(QStringLiteral("diskGiB")).toInteger();
    return r;
}

HostResources HostResources::detect(const QString &path)
{
    HostResources host;
    host.threads = qMax(1, QThread::idealThreadCount());
    QFile meminfo(QStringLiteral("/proc/meminfo"));
    if (meminfo.open(QIODevice::ReadOnly)) {
        for (const QByteArray &line : meminfo.readAll().split('\n')) {
            if (!line.startsWith("MemTotal:")) continue;
            const QList<QByteArray> parts = line.simplified().split(' ');
            if (parts.size() >= 2) host.memoryMiB = parts.at(1).toLongLong() / 1024;
        }
    }
    const QStorageInfo storage(path.isEmpty() ? QDir::homePath() : path);
    if (storage.isValid()) host.diskFreeGiB = storage.bytesAvailable() / (qint64(1) << 30);
    return host;
}

HostResources HostResources::fromJson(const QJsonObject &object)
{
    HostResources host;
    host.threads = object.value(QStringLiteral("threads")).toInt();
    host.memoryMiB = object.value(QStringLiteral("memoryMiB")).toInteger();
    host.diskFreeGiB = object.value(QStringLiteral("diskFreeGiB")).toInteger();
    return host;
}

Capabilities Capabilities::fromReplies(const QJsonObject &providersReply, const QJsonObject &hostReply, const HostResources &host)
{
    Capabilities caps;
    caps.host = host;
    for (const QJsonValue &value : providersReply.value(QStringLiteral("providers")).toArray()) {
        const QJsonObject record = value.toObject();
        ProviderStatus status;
        status.id = record.value(QStringLiteral("id")).toString();
        status.status = record.value(QStringLiteral("status")).toString();
        status.reason = record.value(QStringLiteral("reason")).toString();
        if (!status.id.isEmpty()) caps.providers.insert(status.id, status);
    }
    for (const QJsonValue &value : hostReply.value(QStringLiteral("report")).toObject().value(QStringLiteral("evidence")).toArray()) {
        const QJsonObject item = value.toObject();
        if (item.value(QStringLiteral("status")).toString() == QLatin1String("AVAILABLE"))
            caps.evidence.insert(item.value(QStringLiteral("capability")).toString());
    }
    return caps;
}

QJsonObject ValidationResult::toJson() const
{
    QJsonObject object{{QStringLiteral("code"), code}, {QStringLiteral("key"), translationKey}, {QStringLiteral("text"), text}};
    if (!field.isEmpty()) object.insert(QStringLiteral("field"), field);
    return object;
}

static QJsonValue readJson(const QString &path, QString *error)
{
    QFile file(path);
    if (!file.open(QIODevice::ReadOnly)) {
        *error = QStringLiteral("cannot read %1").arg(path);
        return {};
    }
    QJsonParseError parse;
    const QJsonDocument document = QJsonDocument::fromJson(file.readAll(), &parse);
    if (parse.error != QJsonParseError::NoError) {
        *error = QStringLiteral("%1: %2 at offset %3").arg(path, parse.errorString()).arg(parse.offset);
        return {};
    }
    return document.isArray() ? QJsonValue(document.array()) : QJsonValue(document.object());
}

static Resources resourcesFrom(const QJsonValue &value) { return Resources::fromJson(value.toObject()); }

std::optional<Contract> Contract::load(const QString &directory, QString *error)
{
    QString ignored;
    if (!error) error = &ignored;
    const QDir dir(directory);
    const QJsonObject root = readJson(dir.filePath(QStringLiteral("contract.json")), error).toObject();
    if (!error->isEmpty()) return std::nullopt;
    if (root.value(QStringLiteral("contract")).toString() != QLatin1String("rainbow-environment-plan")) {
        *error = QStringLiteral("%1 is not a rainbow-environment-plan contract").arg(directory);
        return std::nullopt;
    }
    Contract c;
    c.m_version = root.value(QStringLiteral("version")).toInt();
    const QJsonObject files = root.value(QStringLiteral("files")).toObject();
    auto part = [&](const char *name) {
        return readJson(dir.filePath(files.value(QLatin1String(name)).toString()), error).toArray();
    };

    for (const QJsonValue &v : part("questions")) {
        const QJsonObject o = v.toObject();
        Question q;
        q.id = o.value(QStringLiteral("id")).toString();
        q.key = o.value(QStringLiteral("key")).toString();
        q.text = o.value(QStringLiteral("text")).toString();
        q.multi = o.value(QStringLiteral("multi")).toBool();
        q.ordered = o.value(QStringLiteral("ordered")).toBool();
        for (const QJsonValue &cv : o.value(QStringLiteral("choices")).toArray()) {
            const QJsonObject co = cv.toObject();
            Choice choice;
            choice.id = co.value(QStringLiteral("id")).toString();
            choice.label = co.value(QStringLiteral("label")).toString();
            choice.help = co.value(QStringLiteral("help")).toString();
            choice.need = co.value(QStringLiteral("need")).toString();
            for (const QJsonValue &iv : co.value(QStringLiteral("implies")).toArray()) {
                const QJsonObject io = iv.toObject();
                choice.implies.append({io.value(QStringLiteral("key")).toString(), io.value(QStringLiteral("value")), io.value(QStringLiteral("reason")).toString()});
            }
            q.choices.append(choice);
        }
        c.m_questions.append(q);
    }
    for (const QJsonValue &v : part("providers")) {
        const QJsonObject o = v.toObject();
        ProviderDescriptor p;
        p.id = o.value(QStringLiteral("id")).toString();
        p.name = o.value(QStringLiteral("name")).toString();
        p.family = o.value(QStringLiteral("family")).toString();
        p.isolation = o.value(QStringLiteral("isolation")).toString();
        p.create = o.value(QStringLiteral("create")).toString();
        p.workloads = strings(o.value(QStringLiteral("workloads")));
        p.os = strings(o.value(QStringLiteral("os")));
        p.display = strings(o.value(QStringLiteral("display")));
        p.files = strings(o.value(QStringLiteral("files")));
        p.network = strings(o.value(QStringLiteral("network")));
        p.devices = strings(o.value(QStringLiteral("devices")));
        p.persistence = strings(o.value(QStringLiteral("persistence")));
        p.panels = strings(o.value(QStringLiteral("panels")));
        p.alwaysGrants = o.value(QStringLiteral("alwaysGrants")).toObject();
        const QJsonObject limits = o.value(QStringLiteral("limits")).toObject();
        for (auto it = limits.begin(); it != limits.end(); ++it) p.limits.insert(it.key(), it.value().toBool());
        const QJsonObject needs = o.value(QStringLiteral("needsEvidence")).toObject();
        for (auto it = needs.begin(); it != needs.end(); ++it) p.needsEvidence.insert(it.key(), strings(it.value()));
        const QJsonObject warn = o.value(QStringLiteral("warnWithout")).toObject();
        for (auto it = warn.begin(); it != warn.end(); ++it) p.warnWithout.insert(it.key(), it.value().toString());
        const QJsonObject refuses = o.value(QStringLiteral("refuses")).toObject();
        for (auto it = refuses.begin(); it != refuses.end(); ++it) p.refuses.insert(it.key(), it.value().toString());
        c.m_providers.append(p);
    }
    for (const QJsonValue &v : part("os")) {
        const QJsonObject o = v.toObject();
        c.m_os.append({o.value(QStringLiteral("family")).toString(), o.value(QStringLiteral("os")).toString(),
                       resourcesFrom(o.value(QStringLiteral("minimum"))), resourcesFrom(o.value(QStringLiteral("recommended")))});
    }
    for (const QJsonValue &v : part("images")) {
        const QJsonObject o = v.toObject();
        ImageEntry image;
        image.id = o.value(QStringLiteral("id")).toString();
        image.name = o.value(QStringLiteral("name")).toString();
        image.note = o.value(QStringLiteral("note")).toString();
        image.ref = o.value(QStringLiteral("ref")).toString();
        image.os = o.value(QStringLiteral("os")).toString();
        image.family = o.value(QStringLiteral("family")).toString();
        image.isDefault = o.value(QStringLiteral("default")).toBool();
        c.m_images.append(image);
    }
    for (const QJsonValue &v : part("fields")) {
        const QJsonObject o = v.toObject();
        Field f;
        f.id = o.value(QStringLiteral("id")).toString();
        f.label = o.value(QStringLiteral("label")).toString();
        f.type = o.value(QStringLiteral("type")).toString();
        f.unit = o.value(QStringLiteral("unit")).toString();
        f.pattern = o.value(QStringLiteral("pattern")).toString();
        f.limit = o.value(QStringLiteral("limit")).toString();
        f.appliesAt = o.value(QStringLiteral("appliesAt")).toString();
        f.choices = strings(o.value(QStringLiteral("choices")));
        f.modes = strings(o.value(QStringLiteral("modes")));
        f.defaultValue = o.value(QStringLiteral("default"));
        f.min = o.value(QStringLiteral("min")).toDouble();
        f.step = o.value(QStringLiteral("step")).toDouble(1);
        c.m_fields.append(f);
    }
    for (const QJsonValue &v : part("panels")) {
        const QJsonObject o = v.toObject();
        c.m_panels.append({o.value(QStringLiteral("id")).toString(), o.value(QStringLiteral("title")).toString(),
                           strings(o.value(QStringLiteral("needs"))), strings(o.value(QStringLiteral("modes")))});
    }
    for (const QJsonValue &v : part("evidence")) {
        const QJsonObject o = v.toObject();
        c.m_evidence.insert(o.value(QStringLiteral("id")).toString(), o.value(QStringLiteral("label")).toString());
    }
    for (const QJsonValue &v : part("errors")) {
        const QJsonObject o = v.toObject();
        const QString code = o.value(QStringLiteral("code")).toString();
        c.m_errors.insert(code, {o.value(QStringLiteral("key")).toString(), o.value(QStringLiteral("text")).toString()});
        c.m_errorOrder.append(code);
    }
    if (!error->isEmpty()) return std::nullopt;

    for (const QJsonValue &v : root.value(QStringLiteral("isolation")).toArray()) {
        const QJsonObject o = v.toObject();
        c.m_isolation.insert(o.value(QStringLiteral("id")).toString(), {o.value(QStringLiteral("label")).toString(), o.value(QStringLiteral("strength")).toInt()});
    }
    const QJsonObject floor = root.value(QStringLiteral("trustFloor")).toObject();
    for (auto it = floor.begin(); it != floor.end(); ++it) c.m_trustFloor.insert(it.key(), it.value().toString());
    c.m_presets = strings(root.value(QStringLiteral("presets")));
    c.m_defaultPreset = root.value(QStringLiteral("defaultPreset")).toString();
    c.m_hostReserve = root.value(QStringLiteral("hostReserve")).toObject();
    return c;
}

const Contract &Contract::builtin()
{
    static const Contract contract = [] {
        QString error;
        std::optional<Contract> loaded = load(QStringLiteral(":/rainbow-environment-plan/contract"), &error);
        if (!loaded) qFatal("rainbow-environment-plan: the built-in contract does not load: %s", qPrintable(error));
        return *loaded;
    }();
    return contract;
}

const Question *Contract::question(const QString &id) const
{
    for (const Question &q : m_questions) if (q.id == id) return &q;
    return nullptr;
}

const Question *Contract::questionForKey(const QString &key) const
{
    for (const Question &q : m_questions) if (q.key == key) return &q;
    return nullptr;
}

const ProviderDescriptor *Contract::provider(const QString &id) const
{
    for (const ProviderDescriptor &p : m_providers) if (p.id == id) return &p;
    return nullptr;
}

const Field *Contract::field(const QString &id) const
{
    for (const Field &f : m_fields) if (f.id == id) return &f;
    return nullptr;
}

std::optional<OsRequirement> Contract::osRequirement(const QString &family, const QString &os) const
{
    for (const OsRequirement &r : m_os) if (r.family == family && r.os == os) return r;
    return std::nullopt;
}

QString Contract::evidenceLabel(const QString &id) const { return m_evidence.value(id, id); }
QString Contract::isolationLabel(const QString &id) const { return m_isolation.value(id).first; }
int Contract::isolationStrength(const QString &id) const { return m_isolation.value(id).second; }
QString Contract::trustFloor(const QString &trust) const { return m_trustFloor.value(trust); }
QString Contract::errorTranslationKey(const QString &code) const { return m_errors.value(code).first; }
QString Contract::errorSource(const QString &code) const { return m_errors.value(code).second; }

ValidationResult Contract::message(const QString &code, const QStringList &args, const QString &field) const
{
    ValidationResult result;
    result.code = code;
    result.translationKey = errorTranslationKey(code);
    result.field = field;
    QString text = QCoreApplication::translate("RainbowEnvironmentPlan", errorSource(code).toUtf8().constData());
    // Fill %1..%9 in one pass, so text inside an argument is never read as a placeholder.
    QString filled;
    for (int i = 0; i < text.size(); ++i) {
        if (text.at(i) == QLatin1Char('%') && i + 1 < text.size() && text.at(i + 1).isDigit()) {
            const int n = text.at(i + 1).digitValue();
            if (n >= 1 && n <= args.size()) { filled += args.at(n - 1); ++i; continue; }
        }
        filled += text.at(i);
    }
    result.text = filled;
    return result;
}

} // namespace RainbowPlan
