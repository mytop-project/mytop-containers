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
    toolTipMainText: "Environments"
    toolTipSubText: !containers.connected ? "Environments service not reachable"
                  : containers.runningCount + " running"

    // The icon's badge: how many are running, in the warning colour when one needs attention (7.3).
    property var counts: containers.stateCounts()
    Connections {
        target: containers.model
        function onDataChanged() { root.counts = containers.stateCounts() }
        function onModelReset() { root.counts = containers.stateCounts() }
        function onRowsInserted() { root.counts = containers.stateCounts() }
        function onRowsRemoved() { root.counts = containers.stateCounts() }
    }
    compactRepresentation: MouseArea {
        onClicked: root.expanded = !root.expanded
        PlasmaComponents.Label {
            anchors.centerIn: parent
            text: containers.runningCount
            visible: containers.runningCount > 0
            color: root.counts.attention > 0 ? LavenderPalette.caution : LavenderPalette.textPrimary
        }
    }

    // The popup (tracker #1008 7.3): running environments, Start…, devices and Open Environment Manager.
    fullRepresentation: TrayPopup {
        Layout.minimumWidth: 360
        Layout.minimumHeight: 420
        controller: containers
    }
}
