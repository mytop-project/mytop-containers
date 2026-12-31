#include "WorkloadModel.h"
#include "LibvirtKinds.h"

#include <QJsonValue>
#include <QSet>

namespace
{
QString kindLabel(const QString &kind)
{
    if (kind == QLatin1String("ROOTLESS_PODMAN")) {
        return QStringLiteral("Container");
    }
    if (kind == QLatin1String("INTEGRATED_CONTAINER")) {
        return QStringLiteral("Distrobox-style");
    }
    if (LibvirtKinds::isVm(kind)) {
        return QStringLiteral("Virtual machine");
    }
    return QStringLiteral("Workload");
}

QString providerLabel(const QString &kind)
{
    if (kind == QLatin1String("ROOTLESS_PODMAN")) {
        return QStringLiteral("Podman (you)");
    }
    if (kind == QLatin1String("INTEGRATED_CONTAINER")) {
        return QStringLiteral("Distrobox");
    }
    if (LibvirtKinds::isSession(kind)) {
        return QStringLiteral("libvirt (session)");
    }
    if (LibvirtKinds::isSystem(kind)) {
        return QStringLiteral("libvirt (system)");
    }
    return kind.isEmpty() ? QStringLiteral("Unknown") : kind;
}

// From the provider alone: a VM has its own kernel, a rootless container shares it, an integrated one also shares home and
// devices. The daemon's isolation evidence (the environment page's Isolation section) is the authority; this is the table's word.
QString isolationOf(const QJsonObject &item)
{
    const QString reported = item.value(QStringLiteral("isolation")).toString().toLower();
    if (!reported.isEmpty()) {
        return reported;
    }
    const QString kind = item.value(QStringLiteral("kind")).toString();
    if (LibvirtKinds::isVm(kind)) {
        return QStringLiteral("separate");
    }
    if (kind == QLatin1String("ROOTLESS_PODMAN")) {
        return QStringLiteral("contained");
    }
    if (kind == QLatin1String("INTEGRATED_CONTAINER")) {
        return QStringLiteral("integrated");
    }
    return QStringLiteral("unknown");
}

QString isolationLabel(const QString &isolation)
{
    if (isolation == QLatin1String("separate")) {
        return QStringLiteral("Separate computer");
    }
    if (isolation == QLatin1String("contained")) {
        return QStringLiteral("Contained");
    }
    if (isolation == QLatin1String("integrated")) {
        return QStringLiteral("Integrated");
    }
    if (isolation == QLatin1String("administrator")) {
        return QStringLiteral("Administrator-level");
    }
    return QStringLiteral("Unknown");
}

QString environmentKindOf(const QJsonObject &item)
{
    const QString reported = item.value(QStringLiteral("environmentKind")).toString().toLower();
    return reported.isEmpty() ? QStringLiteral("standard") : reported;
}

QString environmentKindLabel(const QString &kind)
{
    return kind.left(1).toUpper() + kind.mid(1);
}

QString stateLabel(const QString &state)
{
    if (state.isEmpty()) {
        return QStringLiteral("State unknown");
    }
    QString text = state;
    text.replace(QLatin1Char('-'), QLatin1Char(' '));
    return text.left(1).toUpper() + text.mid(1);
}

bool hasAction(const QJsonObject &item, const QString &action)
{
    const QJsonArray actions = item.value(QStringLiteral("actions")).toArray();
    for (const QJsonValue &value : actions) {
        if (value.toString() == action) {
            return true;
        }
    }
    return false;
}
}

QString WorkloadModel::stateBucket(const QString &state)
{
    const QString s = state.toLower();
    if (s == QLatin1String("running")) {
        return QStringLiteral("running");
    }
    if (s == QLatin1String("paused") || s == QLatin1String("suspended")) {
        return QStringLiteral("paused");
    }
    if (s.isEmpty() || s == QLatin1String("unknown") || s == QLatin1String("error") || s == QLatin1String("failed") || s == QLatin1String("dead")
        || s == QLatin1String("crashed")) {
        return QStringLiteral("attention");
    }
    return QStringLiteral("stopped");
}

WorkloadModel::WorkloadModel(QObject *parent)
    : QAbstractListModel(parent)
{
}

int WorkloadModel::rowCount(const QModelIndex &parent) const
{
    return parent.isValid() ? 0 : m_items.size();
}

int WorkloadModel::count() const
{
    return m_items.size();
}

QHash<int, QByteArray> WorkloadModel::roleNames() const
{
    return {
        {WorkloadIdRole, "workloadId"},
        {NameRole, "name"},
        {KindRole, "kind"},
        {KindLabelRole, "kindLabel"},
        {InstanceIdRole, "instanceId"},
        {GroupRole, "group"},
        {WorkloadStateRole, "workloadState"},
        {StateLabelRole, "stateLabel"},
        {CanStartRole, "canStart"},
        {CanStopRole, "canStop"},
        {CanPauseRole, "canPause"},
        {CanResumeRole, "canResume"},
        {CanDisplayRole, "canDisplay"},
        {CanConsoleRole, "canConsole"},
        {CanTerminalRole, "canTerminal"},
        {ExportableRole, "exportable"},
        {FeedbackRole, "feedback"},
        {CanForceStopRole, "canForceStop"},
        {ProviderLabelRole, "provider"},
        {IsolationRole, "isolation"},
        {IsolationLabelRole, "isolationLabel"},
        {EnvironmentKindRole, "environmentKind"},
        {EnvironmentKindLabelRole, "environmentKindLabel"},
    };
}

QVariant WorkloadModel::data(const QModelIndex &index, int role) const
{
    if (!index.isValid() || index.row() < 0 || index.row() >= m_items.size()) {
        return {};
    }
    const QJsonObject &item = m_items.at(index.row());
    switch (role) {
    case WorkloadIdRole:
        return item.value(QStringLiteral("id")).toString();
    case NameRole:
        return item.value(QStringLiteral("name")).toString();
    case KindRole:
        return item.value(QStringLiteral("kind")).toString();
    case KindLabelRole:
        return kindLabel(item.value(QStringLiteral("kind")).toString());
    case ProviderLabelRole:
        return providerLabel(item.value(QStringLiteral("kind")).toString());
    case IsolationRole:
        return isolationOf(item);
    case IsolationLabelRole:
        return isolationLabel(isolationOf(item));
    case EnvironmentKindRole:
        return environmentKindOf(item);
    case EnvironmentKindLabelRole:
        return environmentKindLabel(environmentKindOf(item));
    case InstanceIdRole:
        return item.value(QStringLiteral("instanceId")).toString();
    case GroupRole:
        return item.value(QStringLiteral("group")).toString();
    case WorkloadStateRole:
        return item.value(QStringLiteral("state")).toString();
    case StateLabelRole:
        return stateLabel(item.value(QStringLiteral("state")).toString());
    case CanStartRole:
        return hasAction(item, QStringLiteral("START"));
    case CanStopRole:
        return hasAction(item, QStringLiteral("STOP"));
    case CanPauseRole:
        return hasAction(item, QStringLiteral("PAUSE"));
    case CanResumeRole:
        return hasAction(item, QStringLiteral("RESUME"));
    case CanDisplayRole:
        return item.value(QStringLiteral("display")).toBool();
    case CanConsoleRole:
        return item.value(QStringLiteral("console")).toBool();
    case CanTerminalRole: {
        // A shell inside a running container. Virtual machines have a console instead.
        const QString kind = item.value(QStringLiteral("kind")).toString();
        return (kind == QLatin1String("ROOTLESS_PODMAN") || kind == QLatin1String("INTEGRATED_CONTAINER"))
            && item.value(QStringLiteral("state")).toString() == QLatin1String("running");
    }
    case ExportableRole:
        return item.value(QStringLiteral("exportable")).toBool();
    case CanForceStopRole:
        return hasAction(item, QStringLiteral("FORCE_STOP"));
    case FeedbackRole: {
        const auto note = m_feedback.value(item.value(QStringLiteral("id")).toString());
        return note.first == item.value(QStringLiteral("instanceId")).toString() ? note.second : QString();
    }
    default:
        return {};
    }
}

void WorkloadModel::setFeedback(const QString &id, const QString &instanceId, const QString &text)
{
    m_feedback.insert(id, {instanceId, text});
    for (int row = 0; row < m_items.size(); ++row) {
        if (m_items.at(row).value(QStringLiteral("id")).toString() == id) {
            Q_EMIT dataChanged(index(row), index(row), {FeedbackRole});
        }
    }
}

void WorkloadModel::setWorkloads(const QJsonArray &workloads)
{
    QVector<QJsonObject> next;
    for (const QJsonValue &value : workloads) {
        if (value.isObject()) {
            next.append(value.toObject());
        }
    }
    auto idOf = [](const QJsonObject &item) { return item.value(QStringLiteral("id")).toString(); };
    const int before = m_items.size();

    // Update the rows by their id and never reset the model: a reset would rebuild every row, send the list back to its top and
    // close any menu or question a row had open. Rows that left go first, then each position takes what belongs there.
    QSet<QString> wanted;
    for (const QJsonObject &item : next) {
        wanted.insert(idOf(item));
    }
    for (int row = m_items.size() - 1; row >= 0; --row) {
        if (!wanted.contains(idOf(m_items.at(row)))) {
            beginRemoveRows(QModelIndex(), row, row);
            m_items.removeAt(row);
            endRemoveRows();
        }
    }
    for (int row = 0; row < next.size(); ++row) {
        const QString id = idOf(next.at(row));
        int found = -1;
        for (int j = row; j < m_items.size(); ++j) {
            if (idOf(m_items.at(j)) == id) {
                found = j;
                break;
            }
        }
        if (found < 0) {
            beginInsertRows(QModelIndex(), row, row);
            m_items.insert(row, next.at(row));
            endInsertRows();
            continue;
        }
        if (found != row) {
            beginMoveRows(QModelIndex(), found, found, QModelIndex(), row);
            m_items.move(found, row);
            endMoveRows();
        }
        if (m_items.at(row) != next.at(row)) {
            m_items[row] = next.at(row);
            Q_EMIT dataChanged(index(row), index(row));
        }
    }
    if (before != m_items.size()) {
        Q_EMIT countChanged();
    }
}

int WorkloadModel::runningCount() const
{
    int running = 0;
    for (const QJsonObject &item : m_items) {
        if (item.value(QStringLiteral("state")).toString() == QLatin1String("running")) {
            ++running;
        }
    }
    return running;
}

QJsonObject WorkloadModel::workload(const QString &id) const
{
    for (const QJsonObject &item : m_items) {
        if (item.value(QStringLiteral("id")).toString() == id) {
            return item;
        }
    }
    return {};
}

QVariantMap WorkloadModel::get(const QString &id) const
{
    QVariantMap map;
    for (int row = 0; row < rowCount(); ++row) {
        const QModelIndex idx = index(row, 0);
        if (data(idx, WorkloadIdRole).toString() != id) {
            continue;
        }
        const QHash<int, QByteArray> names = roleNames();
        for (auto it = names.constBegin(); it != names.constEnd(); ++it) {
            map.insert(QString::fromLatin1(it.value()), data(idx, it.key()));
        }
        break;
    }
    return map;
}

bool WorkloadModel::allows(const QString &id, const QString &action) const
{
    const QJsonObject item = workload(id);
    return !item.isEmpty() && hasAction(item, action.toUpper());
}
