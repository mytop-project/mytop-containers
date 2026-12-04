#include <KPluginFactory>
#include <KQuickConfigModule>

/// The Settings module. The page itself is QML (kcm/contents/ui/main.qml, installed as the kpackage
/// kcms/kcm_lavender_containers); this class is the compiled plugin Plasma's System Settings and kcmshell6 load.
class LavenderContainersKcm : public KQuickConfigModule
{
    Q_OBJECT
public:
    LavenderContainersKcm(QObject *parent, const KPluginMetaData &metaData)
        : KQuickConfigModule(parent, metaData)
    {
        setButtons(KQuickConfigModule::NoAdditionalButton);
    }
};

K_PLUGIN_CLASS_WITH_JSON(LavenderContainersKcm, "kcm_lavender_containers.json")

#include "LavenderContainersKcm.moc"
