#include "Register.h"

#include "ContainersController.h"
#include "WorkloadFilter.h"
#include "WorkloadModel.h"

#include <QQmlEngine>
#include <QUrl>

void LavenderContainers::registerTypes()
{
    static bool done = false;
    if (done) {
        return;
    }
    done = true;
    const char *uri = "Lavender.Containers";
    qmlRegisterType<ContainersController>(uri, 1, 0, "ContainersController");
    qmlRegisterUncreatableType<WorkloadModel>(uri, 1, 0, "WorkloadModel", QStringLiteral("Owned by ContainersController"));
    qmlRegisterUncreatableType<WorkloadFilter>(uri, 1, 0, "WorkloadFilter", QStringLiteral("Owned by ContainersController"));
    qmlRegisterSingletonType(QUrl(QStringLiteral("qrc:/Lavender/Containers/LavenderPalette.qml")), uri, 1, 0, "LavenderPalette");
    const char *views[] = {"EnvironmentsPage", "CreateEnvironmentPage", "EnvironmentDetailsPage", "ContainersView", "WorkloadList", "IsolationView", "CreateContainerForm", "CreateVmForm", "CreationStatus", "LavenderCheckBox", "PlainComboBox", "ManagerWindow", "ManagerNavBar", "ModeNote", "TemplatesPage", "SettingsPage", "PlanCreatePage", "HostStackCheck", "ActivityPage", "ProvidersPage", "TrayPopup"};
    for (const char *view : views) {
        qmlRegisterType(QUrl(QStringLiteral("qrc:/Lavender/Containers/%1.qml").arg(QLatin1String(view))), uri, 1, 0, view);
    }
}
