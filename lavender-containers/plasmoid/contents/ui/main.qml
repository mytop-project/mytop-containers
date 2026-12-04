import QtQuick
import QtQuick.Layouts
import org.kde.plasma.plasmoid
import org.kde.plasma.components as PlasmaComponents
import org.kde.notification
import Lavender.Containers 1.0

// A panel applet based on KDE Plasma. All content comes from the Lavender.Containers module; this file only adapts
// it to the panel: the compact icon with a running count, the popup, and desktop notifications.
// Not run in CI (needs the Plasma libraries); see lavender-containers/README.md.
PlasmoidItem {
    id: root

    ContainersController {
        id: containers
        Component.onCompleted: startPolling()
    }

    Notification {
        id: toast
        componentName: "plasma_workspace"
        eventId: "notification"
        iconName: "lavender-containers"
    }
    Connections {
        target: containers
        function onNotification(title, body, isError) {
            toast.title = title
            toast.text = body
            toast.urgency = isError ? Notification.HighUrgency : Notification.NormalUrgency
            toast.sendEvent()
        }
    }

    Plasmoid.icon: "lavender-containers"
    toolTipMainText: "Containers and Virtual Machines"
    toolTipSubText: !containers.connected ? "Container service not reachable"
                  : containers.runningCount + " running"

    compactRepresentation: MouseArea {
        onClicked: root.expanded = !root.expanded
        PlasmaComponents.Label {
            anchors.centerIn: parent
            text: containers.runningCount
            visible: containers.runningCount > 0
        }
    }

    fullRepresentation: ColumnLayout {
        Layout.minimumWidth: 360
        Layout.minimumHeight: 420
        ContainersView {
            Layout.fillWidth: true
            Layout.fillHeight: true
            controller: containers
            onIsolationRequested: workloadId => { containers.loadIsolation(workloadId) }
        }
        IsolationView {
            Layout.fillWidth: true
            visible: containers.isolation.type !== undefined
            panel: containers.isolation
        }
    }
}
