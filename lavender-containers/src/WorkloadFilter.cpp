#include "WorkloadFilter.h"

#include "WorkloadModel.h"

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
    const QString value = (groupBy == QLatin1String("group") || groupBy == QLatin1String("kind") || groupBy == QLatin1String("state")) ? groupBy : QStringLiteral("none");
    if (m_groupBy == value) {
        return;
    }
    m_groupBy = value;
    reorder();
    Q_EMIT groupByChanged();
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
    // Without grouping the daemon's own order stays; with it, sections are kept together and sorted by name inside.
    if (m_groupBy == QLatin1String("none")) {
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
    }
    return value;
}

bool WorkloadFilter::filterAcceptsRow(int sourceRow, const QModelIndex &sourceParent) const
{
    const QString needle = m_query.trimmed();
    if (needle.isEmpty() || !sourceModel()) {
        return true;
    }
    const QModelIndex index = sourceModel()->index(sourceRow, 0, sourceParent);
    for (const int role : {int(WorkloadModel::NameRole), int(WorkloadModel::KindLabelRole), int(WorkloadModel::StateLabelRole), int(WorkloadModel::GroupRole)}) {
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
    return QString::compare(sourceModel()->data(left, WorkloadModel::NameRole).toString(), sourceModel()->data(right, WorkloadModel::NameRole).toString(), Qt::CaseInsensitive) < 0;
}
