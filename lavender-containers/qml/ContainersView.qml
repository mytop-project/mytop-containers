import QtQuick
import QtQuick.Controls

// The applet's expanded view and the settings module's list share this one component.
Rectangle {
    id: view

    property var controller
    signal isolationRequested(string workloadId)
    signal viewerRequested(string workloadId, string which)

    implicitWidth: 360
    implicitHeight: 420
    color: LavenderPalette.surface

    Column {
        anchors.fill: parent
        anchors.margins: LavenderPalette.spacing
        spacing: LavenderPalette.spacing

        Label {
            objectName: "banner"
            visible: !!view.controller && !view.controller.connected
            width: parent.width
            wrapMode: Text.Wrap
            color: LavenderPalette.caution
            text: view.controller
                  ? (view.controller.serviceDown
                     ? view.controller.error
                     : "Showing the last known state. " + (view.controller.error.length > 0 ? view.controller.error : "Waiting for the container service."))
                  : ""
        }
        Label {
            objectName: "resultLabel"
            visible: !!view.controller && view.controller.lastResult.length > 0
            width: parent.width
            wrapMode: Text.Wrap
            color: !!view.controller && view.controller.lastResultIsError ? LavenderPalette.danger : LavenderPalette.textMuted
            text: view.controller ? view.controller.lastResult : ""
        }
        Label {
            objectName: "emptyLabel"
            visible: !!view.controller && view.controller.connected && view.controller.model.count === 0
            width: parent.width
            wrapMode: Text.Wrap
            color: LavenderPalette.textMuted
            text: "No containers or virtual machines yet. Add one in Settings."
        }
        WorkloadList {
            width: parent.width
            height: parent.height - y
            controller: view.controller
            onIsolationRequested: workloadId => view.isolationRequested(workloadId)
            onViewerRequested: (workloadId, which) => {
                view.controller.openViewer(workloadId, which)
                view.viewerRequested(workloadId, which)
            }
        }
    }
}
