#include "WorkloadModel.h"

#include <QJsonValue>

namespace
{
QString kindLabel(const QString &kind)
{
    if (kind == QLatin1String("ROOTLESS_PODMAN")) {
        return QStringLiteral("Container");
    }
    if (kind == QLatin1String("INTEGRATED_CONTAINER")) {
        return QStringLiteral("Integrated container");
    }
    if (kind == QLatin1String("LIBVIRT_QEMU_SESSION")) {
        return QStringLiteral("Virtual machine");
    }
    return QStringLiteral("Workload");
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
        {ExportableRole, "exportable"},
        {FeedbackRole, "feedback"},
        {CanForceStopRole, "canForceStop"},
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
    const int before = m_items.size();
    beginResetModel();
    m_items.clear();
    for (const QJsonValue &value : workloads) {
        if (value.isObject()) {
            m_items.append(value.toObject());
        }
    }
    endResetModel();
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

bool WorkloadModel::allows(const QString &id, const QString &action) const
{
    const QJsonObject item = workload(id);
    return !item.isEmpty() && hasAction(item, action.toUpper());
}
