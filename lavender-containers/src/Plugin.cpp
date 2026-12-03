#include "Register.h"

#include <QQmlExtensionPlugin>

class LavenderContainersPlugin : public QQmlExtensionPlugin
{
    Q_OBJECT
    Q_PLUGIN_METADATA(IID QQmlExtensionInterface_iid)
public:
    void registerTypes(const char *uri) override
    {
        Q_UNUSED(uri)
        LavenderContainers::registerTypes();
    }
};

#include "Plugin.moc"
