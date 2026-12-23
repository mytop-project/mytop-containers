#pragma once

#include <QSortFilterProxyModel>

// What the list shows: the workloads that match the search text, in groups. It only narrows and orders what the daemon
// reported; it never changes or invents a workload.
class WorkloadFilter : public QSortFilterProxyModel
{
    Q_OBJECT
    Q_PROPERTY(QString query READ query WRITE setQuery NOTIFY queryChanged)
    // "none", "group", "kind", "environmentKind", "provider", "isolation" or "state".
    Q_PROPERTY(QString groupBy READ groupBy WRITE setGroupBy NOTIFY groupByChanged)
    Q_PROPERTY(int matchCount READ matchCount NOTIFY matchCountChanged)
    // The table column order uses the same category keys plus "name"; "none" keeps daemon order. Ties fall back to the name.
    Q_PROPERTY(QString sortBy READ sortBy WRITE setSortBy NOTIFY sortByChanged)
    Q_PROPERTY(bool sortDescending READ sortDescending WRITE setSortDescending NOTIFY sortByChanged)
    // Only one status-bar count: "running", "paused", "stopped", "attention", or empty for every state (6.1.2).
    Q_PROPERTY(QString stateFilter READ stateFilter WRITE setStateFilter NOTIFY stateFilterChanged)
    // Only one kind of environment (the filter chips, 6.2.2): "template", "disposable", "service", or empty for all.
    Q_PROPERTY(QString kindFilter READ kindFilter WRITE setKindFilter NOTIFY kindFilterChanged)

public:
    explicit WorkloadFilter(QObject *parent = nullptr);

    QString query() const;
    void setQuery(const QString &query);
    QString groupBy() const;
    void setGroupBy(const QString &groupBy);
    int matchCount() const;
    QString sortBy() const;
    void setSortBy(const QString &sortBy);
    bool sortDescending() const;
    void setSortDescending(bool descending);
    QString stateFilter() const;
    void setStateFilter(const QString &filter);
    QString kindFilter() const;
    void setKindFilter(const QString &filter);

    void setSourceModel(QAbstractItemModel *model) override;
    QVariant data(const QModelIndex &index, int role) const override;
    QHash<int, QByteArray> roleNames() const override;

Q_SIGNALS:
    void queryChanged();
    void groupByChanged();
    void matchCountChanged();
    void sortByChanged();
    void stateFilterChanged();
    void kindFilterChanged();

protected:
    bool filterAcceptsRow(int sourceRow, const QModelIndex &sourceParent) const override;
    bool lessThan(const QModelIndex &left, const QModelIndex &right) const override;

private:
    QString sectionFor(const QModelIndex &sourceIndex) const;
    void reorder();

    QString m_query;
    QString m_stateFilter;
    QString m_kindFilter;
    QString m_groupBy = QStringLiteral("none");
    QString m_sortBy = QStringLiteral("none");
    bool m_sortDescending = false;
    int m_lastCount = -1;
    int m_sectionRole = 0;
};
