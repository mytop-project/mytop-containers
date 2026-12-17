#pragma once

#include <QSortFilterProxyModel>

// What the list shows: the workloads that match the search text, in groups. It only narrows and orders what the daemon
// reported; it never changes or invents a workload.
class WorkloadFilter : public QSortFilterProxyModel
{
    Q_OBJECT
    Q_PROPERTY(QString query READ query WRITE setQuery NOTIFY queryChanged)
    // "none", "group", "kind" or "state".
    Q_PROPERTY(QString groupBy READ groupBy WRITE setGroupBy NOTIFY groupByChanged)
    Q_PROPERTY(int matchCount READ matchCount NOTIFY matchCountChanged)

public:
    explicit WorkloadFilter(QObject *parent = nullptr);

    QString query() const;
    void setQuery(const QString &query);
    QString groupBy() const;
    void setGroupBy(const QString &groupBy);
    int matchCount() const;

    void setSourceModel(QAbstractItemModel *model) override;
    QVariant data(const QModelIndex &index, int role) const override;
    QHash<int, QByteArray> roleNames() const override;

Q_SIGNALS:
    void queryChanged();
    void groupByChanged();
    void matchCountChanged();

protected:
    bool filterAcceptsRow(int sourceRow, const QModelIndex &sourceParent) const override;
    bool lessThan(const QModelIndex &left, const QModelIndex &right) const override;

private:
    QString sectionFor(const QModelIndex &sourceIndex) const;
    void reorder();

    QString m_query;
    QString m_groupBy = QStringLiteral("none");
    int m_lastCount = -1;
    int m_sectionRole = 0;
};
