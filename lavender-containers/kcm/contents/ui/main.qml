import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import org.kde.kcmutils as KCM
import Lavender.Containers 1.0

// The settings module: the same Environments page the Environment Manager window shows, including creating a container or
// a virtual machine, so Settings and the manager never differ. Embedded in the plugin as
// :/kcm/kcm_lavender_containers/main.qml. Not run in CI (needs the KDE frameworks); see lavender-containers/README.md.
KCM.AbstractKCM {
    id: page

    ContainersController {
        id: containers
        Component.onCompleted: startPolling()
    }

    EnvironmentsPage {
        anchors.fill: parent
        manager: containers
    }
}
