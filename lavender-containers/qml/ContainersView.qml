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
        Column {
            width: parent.width
            visible: !!view.controller && view.controller.lastResult.length > 0
            spacing: LavenderPalette.spacing / 2
            Label {
                objectName: "resultLabel"
                width: parent.width
                wrapMode: Text.Wrap
                color: !!view.controller && view.controller.lastResultIsError ? LavenderPalette.danger : LavenderPalette.textMuted
                text: view.controller ? view.controller.lastResult : ""
            }
            // What can be done about it, and the exact reason on request.
            Flow {
                width: parent.width
                spacing: LavenderPalette.spacing / 2
                visible: !!view.controller && (view.controller.lastResultAction.length > 0 || view.controller.lastResultDetail.length > 0)
                Button {
                    objectName: "resultActionButton"
                    visible: !!view.controller && view.controller.lastResultAction === "forceStop"
                    text: "Force stop"
                    onClicked: view.controller.askForceStop()
                }
                Button {
                    objectName: "resultDetailsButton"
                    visible: !!view.controller && view.controller.lastResultDetail.length > 0
                    text: details.visible ? "Hide details" : "Details"
                    onClicked: details.visible = !details.visible
                }
            }
            Label {
                id: details
                objectName: "resultDetailLabel"
                visible: false
                width: parent.width
                wrapMode: Text.Wrap
                color: LavenderPalette.textMuted
                font.pixelSize: LavenderPalette.fontSizeSmall
                text: view.controller ? view.controller.lastResultDetail : ""
            }
            Connections {
                target: view.controller
                // A new result closes the old result's details.
                function onLastResultChanged() { details.visible = false }
            }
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
