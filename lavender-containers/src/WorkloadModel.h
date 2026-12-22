#pragma once

#include <QAbstractListModel>
#include <QJsonArray>
#include <QJsonObject>
#include <QHash>
#include <QPair>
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
        CanTerminalRole,
        ExportableRole,
        FeedbackRole,
        CanForceStopRole,
        /// The provider instance in words: "Podman (you)", "Distrobox", "libvirt (session)" (tracker #1008 6.2.3).
        ProviderLabelRole,
        /// How far it is kept apart from this computer: "separate", "contained", "integrated" or "unknown" (6.2.5).
        IsolationRole,
        IsolationLabelRole,
        /// What it is for: "standard", "template", "disposable", "standalone" or "service"; "standard" until the daemon says.
        EnvironmentKindRole,
        EnvironmentKindLabelRole,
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
    /// Feedback belongs to one instance of one workload. It is shown only while that instance is the current one.
    void setFeedback(const QString &id, const QString &instanceId, const QString &text);
    bool allows(const QString &id, const QString &action) const;
    /// One workload as the list sees it (every role by name), or an empty map when the id is unknown.
    Q_INVOKABLE QVariantMap get(const QString &id) const;
    /// Which status-bar count a daemon state falls in: "running", "paused", "attention" (unknown or failed) or "stopped".
    static QString stateBucket(const QString &state);

Q_SIGNALS:
    void countChanged();

private:
    QVector<QJsonObject> m_items;
    QHash<QString, QPair<QString, QString>> m_feedback;
};
