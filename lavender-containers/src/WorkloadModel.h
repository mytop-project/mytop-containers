#pragma once

#include <QAbstractListModel>
#include <QJsonArray>
#include <QJsonObject>
#include <QVector>

class WorkloadModel : public QAbstractListModel
{
    Q_OBJECT
    Q_PROPERTY(int count READ count NOTIFY countChanged)
public:
    enum Role {
        WorkloadIdRole = Qt::UserRole + 1,
        NameRole,
        KindRole,
        KindLabelRole,
        InstanceIdRole,
        GroupRole,
        WorkloadStateRole,
        StateLabelRole,
        CanStartRole,
        CanStopRole,
        CanPauseRole,
        CanResumeRole,
        CanDisplayRole,
        CanConsoleRole,
        ExportableRole,
    };

    explicit WorkloadModel(QObject *parent = nullptr);

    int rowCount(const QModelIndex &parent = QModelIndex()) const override;
    QVariant data(const QModelIndex &index, int role) const override;
    QHash<int, QByteArray> roleNames() const override;

    int count() const;
    void setWorkloads(const QJsonArray &workloads);
    int runningCount() const;
    /// Empty when the workload is unknown.
    QJsonObject workload(const QString &id) const;
    bool allows(const QString &id, const QString &action) const;

Q_SIGNALS:
    void countChanged();

private:
    QVector<QJsonObject> m_items;
};
