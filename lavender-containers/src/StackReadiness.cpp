#include "ContainersController.h"

#include <QFile>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QMap>
#include <QRegularExpression>
#include <QSet>

// The catalog describes requirements, not installed software. Only the service's current probes establish status.
QVariantMap ContainersController::stackReadiness(const QVariantMap &plan, const QString &requestedFamily, bool full, bool seed) const
{
    const QString family = plan.value(QStringLiteral("family")).toString().isEmpty()
        ? requestedFamily : plan.value(QStringLiteral("family")).toString();
    const bool loaded = m_capabilities.value(QStringLiteral("loaded")).toBool() && m_providers.value(QStringLiteral("loaded")).toBool();
    QVariantMap result{{QStringLiteral("loaded"), loaded}, {QStringLiteral("blocking"), 0}, {QStringLiteral("rows"), QVariantList{}},
                       {QStringLiteral("command"), QString()}, {QStringLiteral("restart"), false}};
    if (family != QLatin1String("vm") && family != QLatin1String("container")) return result;

    QFile catalog(QStringLiteral(":/rainbow-stack/requirements.json"));
    if (!catalog.open(QIODevice::ReadOnly)) {
        result.insert(QStringLiteral("loaded"), false);
        return result;
    }
    const QJsonArray entries = QJsonDocument::fromJson(catalog.readAll()).array();
    if (entries.isEmpty()) {
        result.insert(QStringLiteral("loaded"), false);
        return result;
    }
    const QVariantMap requirements = plan.value(QStringLiteral("requirements")).toMap();
    const auto answer = [&requirements](const char *key) { return requirements.value(QLatin1String(key)).toMap().value(QStringLiteral("value")); };
    const QString provider = plan.value(QStringLiteral("provider")).toString().isEmpty()
        ? plan.value(QStringLiteral("conflict")).toMap().value(QStringLiteral("closest")).toString()
        : plan.value(QStringLiteral("provider")).toString();
    QSet<QString> tags{QStringLiteral("base")};
    if (answer("display").toString() == QLatin1String("full-desktop")) tags.insert(QStringLiteral("desktop"));
    const QString files = answer("files").toString();
    if (!files.isEmpty() && files != QLatin1String("none")) {
        tags.insert(QStringLiteral("files"));
        if (provider == QLatin1String("libvirt-system")) {
            tags.insert(QStringLiteral("system-files"));
            if (files == QLatin1String("chosen-read") || files == QLatin1String("home-read")) tags.insert(QStringLiteral("system-readonly"));
        }
    }
    if (answer("network").toString() == QLatin1String("host")) tags.insert(QStringLiteral("host-network"));
    if (answer("network").toString() == QLatin1String("internet")) tags.insert(QStringLiteral("internet"));
    if (answer("display").toString() == QLatin1String("app-window") && provider != QLatin1String("distrobox"))
        tags.insert(QStringLiteral("app-window"));
    if (answer("os").toString() == QLatin1String("windows")) tags.insert(QStringLiteral("windows"));
    if (provider == QLatin1String("distrobox") || plan.value(QStringLiteral("create")).toString() == QLatin1String("distrobox-create"))
        tags.insert(QStringLiteral("distrobox"));
    if (seed) tags.insert(QStringLiteral("seed"));
    const QStringList devices = answer("devices").toStringList();
    // Distrobox always exposes the host's devices when present. Their absence is not a
    // prerequisite for creating a box, unlike an explicit Podman device attachment.
    if (provider != QLatin1String("distrobox")) {
        if (devices.contains(QStringLiteral("sound")) || devices.contains(QStringLiteral("microphone"))) tags.insert(QStringLiteral("audio"));
        for (const QString &device : devices) tags.insert(device);
    }

    const QVariantMap host = m_capabilities.value(QStringLiteral("host")).toMap();
    const QVariantMap distribution = m_capabilities.value(QStringLiteral("distribution")).toMap();
    const QString distro = distribution.value(QStringLiteral("id")).toString();
    const bool fedora = QStringList{QStringLiteral("fedora"), QStringLiteral("bazzite"), QStringLiteral("bluefin"), QStringLiteral("aurora")}.contains(distro);
    const bool debian = QStringList{QStringLiteral("debian"), QStringLiteral("ubuntu")}.contains(distro);
    const QString packagesKey = fedora ? QStringLiteral("fedora") : debian ? QStringLiteral("debian") : QString();
    const bool imageBased = fedora && distribution.value(QStringLiteral("imageBased")).toBool();
    QMap<QString, QVariantMap> providers;
    for (const QVariant &row : m_providers.value(QStringLiteral("providers")).toList()) {
        const QVariantMap p = row.toMap();
        providers.insert(p.value(QStringLiteral("id")).toString(), p);
    }
    QVariantList rows;
    QStringList packages;
    int blocking = 0;
    for (const QJsonValue &value : entries) {
        const QJsonObject entry = value.toObject();
        if (entry.value(QStringLiteral("family")).toString() != family) continue;
        bool required = false;
        for (const QJsonValue &tag : entry.value(QStringLiteral("when")).toArray())
            if (tags.contains(tag.toString())) required = true;
        if (!required && !full) continue;
        const QString id = entry.value(QStringLiteral("id")).toString();
        QVariantMap probe;
        if (entry.value(QStringLiteral("source")).toString() == QLatin1String("provider")) {
            QString providerId;
            if (id == QLatin1String("PODMAN")) providerId = QStringLiteral("podman-user");
            else if (id == QLatin1String("DISTROBOX")) providerId = QStringLiteral("distrobox");
            else if (id == QLatin1String("LIBVIRT_CONNECTION")) {
                if (provider == QLatin1String("libvirt-session") || provider == QLatin1String("libvirt-system")) providerId = provider;
                else if (providers.value(QStringLiteral("libvirt-session")).value(QStringLiteral("status")).toString() == QLatin1String("AVAILABLE"))
                    providerId = QStringLiteral("libvirt-session");
                else if (providers.value(QStringLiteral("libvirt-system")).value(QStringLiteral("status")).toString() == QLatin1String("AVAILABLE"))
                    providerId = QStringLiteral("libvirt-system");
                else providerId = QStringLiteral("libvirt-session");
            }
            probe = providers.value(providerId);
            if (providerId == QLatin1String("libvirt-session")) {
                const QString error = m_capabilities.value(QStringLiteral("libvirtError")).toString();
                if (!error.isEmpty() || m_capabilities.value(QStringLiteral("arches")).toMap().isEmpty()) {
                    probe.insert(QStringLiteral("status"), QStringLiteral("UNREACHABLE"));
                    probe.insert(QStringLiteral("reason"), error.isEmpty() ? QStringLiteral("Libvirt reported no guest architectures for this session.") : error);
                }
            }
        } else probe = host.value(id).toMap();
        const QString status = probe.value(QStringLiteral("status"), QStringLiteral("UNKNOWN")).toString().toUpper();
        const QString detail = probe.value(QStringLiteral("detail"), probe.value(QStringLiteral("reason"))).toString();
        const bool available = status == QLatin1String("AVAILABLE");
        const bool blocks = required && !entry.value(QStringLiteral("advisory")).toBool();
        if (blocks && !available) ++blocking;
        // A missing system socket or authorization is not proof that libvirt packages are absent.
        const bool confirmedMissingProvider = id != QLatin1String("LIBVIRT_CONNECTION") ||
            probe.value(QStringLiteral("reason")).toString() == QLatin1String("libvirt is not installed.");
        if (!available && confirmedMissingProvider && !packagesKey.isEmpty() && entry.value(QStringLiteral("installable")).toBool() &&
            (status == QLatin1String("UNAVAILABLE") || status == QLatin1String("NOT_INSTALLED"))) {
            for (const QJsonValue &pkg : entry.value(packagesKey).toArray()) {
                const QString name = pkg.toString();
                if (QRegularExpression(QStringLiteral("^[a-z0-9][a-z0-9+.-]*$")).match(name).hasMatch() && !packages.contains(name)) packages.append(name);
            }
        }
        rows.append(QVariantMap{{QStringLiteral("id"), id}, {QStringLiteral("label"), entry.value(QStringLiteral("label")).toString()},
                                {QStringLiteral("status"), status}, {QStringLiteral("available"), available}, {QStringLiteral("required"), blocks},
                                {QStringLiteral("detail"), detail}, {QStringLiteral("note"), entry.value(QStringLiteral("note")).toString()}});
    }
    packages.sort();
    QString command;
    if (!packages.isEmpty()) {
        const QString prefix = imageBased ? QStringLiteral("rpm-ostree install ")
            : fedora ? QStringLiteral("sudo dnf install ") : QStringLiteral("sudo apt install ");
        command = prefix + packages.join(QLatin1Char(' '));
    }
    result.insert(QStringLiteral("rows"), rows);
    result.insert(QStringLiteral("blocking"), blocking);
    result.insert(QStringLiteral("command"), command);
    result.insert(QStringLiteral("restart"), imageBased && !command.isEmpty());
    return result;
}
