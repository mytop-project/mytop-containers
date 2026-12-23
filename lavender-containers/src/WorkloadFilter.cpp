#include "WorkloadFilter.h"

#include "WorkloadModel.h"

#include <QStringList>

WorkloadFilter::WorkloadFilter(QObject *parent)
    : QSortFilterProxyModel(parent)
{
    setDynamicSortFilter(true);
    setSortCaseSensitivity(Qt::CaseInsensitive);
    connect(this, &QAbstractItemModel::rowsInserted, this, &WorkloadFilter::matchCountChanged);
    connect(this, &QAbstractItemModel::rowsRemoved, this, &WorkloadFilter::matchCountChanged);
    connect(this, &QAbstractItemModel::modelReset, this, &WorkloadFilter::matchCountChanged);
    connect(this, &QAbstractItemModel::layoutChanged, this, &WorkloadFilter::matchCountChanged);
}

QString WorkloadFilter::query() const
{
    return m_query;
}

void WorkloadFilter::setQuery(const QString &query)
{
    if (m_query == query) {
        return;
    }
    m_query = query;
    invalidateFilter();
    Q_EMIT queryChanged();
    Q_EMIT matchCountChanged();
}

QString WorkloadFilter::groupBy() const
{
    return m_groupBy;
}

void WorkloadFilter::setGroupBy(const QString &groupBy)
{
    static const QStringList known{QStringLiteral("group"), QStringLiteral("kind"), QStringLiteral("state"),
                                   QStringLiteral("provider"), QStringLiteral("isolation"), QStringLiteral("environmentKind")};
    const QString value = known.contains(groupBy) ? groupBy : QStringLiteral("none");
    if (m_groupBy == value) {
        return;
    }
    m_groupBy = value;
    reorder();
    Q_EMIT groupByChanged();
}

QString WorkloadFilter::sortBy() const
{
    return m_sortBy;
}

void WorkloadFilter::setSortBy(const QString &sortBy)
{
    static const QStringList known{QStringLiteral("name"), QStringLiteral("state"), QStringLiteral("kind"), QStringLiteral("group"),
                                   QStringLiteral("provider"), QStringLiteral("isolation"), QStringLiteral("environmentKind")};
    const QString value = known.contains(sortBy) ? sortBy : QStringLiteral("none");
    if (m_sortBy == value) {
        return;
    }
    m_sortBy = value;
    reorder();
    Q_EMIT sortByChanged();
}

bool WorkloadFilter::sortDescending() const
{
    return m_sortDescending;
}

void WorkloadFilter::setSortDescending(bool descending)
{
    if (m_sortDescending == descending) {
        return;
    }
    m_sortDescending = descending;
    reorder();
    Q_EMIT sortByChanged();
}

int WorkloadFilter::matchCount() const
{
    return rowCount();
}

void WorkloadFilter::setSourceModel(QAbstractItemModel *model)
{
    QSortFilterProxyModel::setSourceModel(model);
    reorder();
}

void WorkloadFilter::reorder()
{
    // Without grouping or a chosen column the daemon's own order stays; with them, sections are kept together and sorted inside.
    if (m_groupBy == QLatin1String("none") && m_sortBy == QLatin1String("none")) {
        sort(-1);
    } else {
        sort(0);
    }
    invalidate();
}

QHash<int, QByteArray> WorkloadFilter::roleNames() const
{
    QHash<int, QByteArray> roles = QSortFilterProxyModel::roleNames();
    roles.insert(Qt::UserRole + 200, "sectionLabel");
    return roles;
}

QVariant WorkloadFilter::data(const QModelIndex &index, int role) const
{
    if (role == Qt::UserRole + 200) {
        return sectionFor(mapToSource(index));
    }
    return QSortFilterProxyModel::data(index, role);
}

QString WorkloadFilter::sectionFor(const QModelIndex &sourceIndex) const
{
    if (!sourceIndex.isValid() || !sourceModel()) {
        return QString();
    }
    QString value;
    if (m_groupBy == QLatin1String("group")) {
        value = sourceModel()->data(sourceIndex, WorkloadModel::GroupRole).toString();
        if (value.isEmpty()) {
            value = QStringLiteral("No group");
        }
    } else if (m_groupBy == QLatin1String("kind")) {
        value = sourceModel()->data(sourceIndex, WorkloadModel::KindLabelRole).toString();
    } else if (m_groupBy == QLatin1String("state")) {
        value = sourceModel()->data(sourceIndex, WorkloadModel::StateLabelRole).toString();
    } else if (m_groupBy == QLatin1String("provider")) {
        value = sourceModel()->data(sourceIndex, WorkloadModel::ProviderLabelRole).toString();
    } else if (m_groupBy == QLatin1String("isolation")) {
        value = sourceModel()->data(sourceIndex, WorkloadModel::IsolationLabelRole).toString();
    } else if (m_groupBy == QLatin1String("environmentKind")) {
        value = sourceModel()->data(sourceIndex, WorkloadModel::EnvironmentKindLabelRole).toString();
    }
    return value;
}

QString WorkloadFilter::stateFilter() const
{
    return m_stateFilter;
}

void WorkloadFilter::setStateFilter(const QString &filter)
{
    if (filter == m_stateFilter) {
        return;
    }
    m_stateFilter = filter;
    invalidateFilter();
    Q_EMIT stateFilterChanged();
    Q_EMIT matchCountChanged();
}

QString WorkloadFilter::kindFilter() const
{
    return m_kindFilter;
}

void WorkloadFilter::setKindFilter(const QString &filter)
{
    if (filter == m_kindFilter) {
        return;
    }
    m_kindFilter = filter;
    invalidateFilter();
    Q_EMIT kindFilterChanged();
    Q_EMIT matchCountChanged();
}

bool WorkloadFilter::filterAcceptsRow(int sourceRow, const QModelIndex &sourceParent) const
{
    if (!sourceModel()) {
        return true;
    }
    const QModelIndex index = sourceModel()->index(sourceRow, 0, sourceParent);
    if (!m_stateFilter.isEmpty()
        && WorkloadModel::stateBucket(sourceModel()->data(index, WorkloadModel::WorkloadStateRole).toString()) != m_stateFilter) {
        return false;
    }
    if (!m_kindFilter.isEmpty() && sourceModel()->data(index, WorkloadModel::EnvironmentKindRole).toString() != m_kindFilter) {
        return false;
    }
    const QString needle = m_query.trimmed();
    if (needle.isEmpty()) {
        return true;
    }
    for (const int role : {int(WorkloadModel::NameRole), int(WorkloadModel::KindLabelRole), int(WorkloadModel::StateLabelRole), int(WorkloadModel::GroupRole),
                           int(WorkloadModel::ProviderLabelRole), int(WorkloadModel::IsolationLabelRole), int(WorkloadModel::EnvironmentKindLabelRole)}) {
        if (sourceModel()->data(index, role).toString().contains(needle, Qt::CaseInsensitive)) {
            return true;
        }
    }
    return false;
}

bool WorkloadFilter::lessThan(const QModelIndex &left, const QModelIndex &right) const
{
    const int bySection = QString::compare(sectionFor(left), sectionFor(right), Qt::CaseInsensitive);
    if (bySection != 0) {
        return bySection < 0;
    }
    const auto text = [this](const QModelIndex &i, int role) { return sourceModel()->data(i, role).toString(); };
    int role = WorkloadModel::NameRole;
    if (m_sortBy == QLatin1String("state")) {
        role = WorkloadModel::StateLabelRole;
    } else if (m_sortBy == QLatin1String("kind")) {
        role = WorkloadModel::KindLabelRole;
    } else if (m_sortBy == QLatin1String("group")) {
        role = WorkloadModel::GroupRole;
    } else if (m_sortBy == QLatin1String("provider")) {
        role = WorkloadModel::ProviderLabelRole;
    } else if (m_sortBy == QLatin1String("isolation")) {
        role = WorkloadModel::IsolationLabelRole;
    } else if (m_sortBy == QLatin1String("environmentKind")) {
        role = WorkloadModel::EnvironmentKindLabelRole;
    }
    int byColumn = QString::compare(text(left, role), text(right, role), Qt::CaseInsensitive);
    if (byColumn == 0 && role != WorkloadModel::NameRole) {
        return QString::compare(text(left, WorkloadModel::NameRole), text(right, WorkloadModel::NameRole), Qt::CaseInsensitive) < 0;
    }
    return m_sortDescending ? byColumn > 0 : byColumn < 0;
}
