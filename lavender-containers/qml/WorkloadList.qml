import QtQuick
import QtQuick.Controls

// One row per workload: name, kind and state, and only the actions the daemon offered for that state.
ListView {
    id: list

    property var controller
    signal isolationRequested(string workloadId)
    signal viewerRequested(string workloadId, string which)

    objectName: "workloadList"
    model: controller ? controller.model : null
    spacing: LavenderPalette.spacing
    clip: true

    delegate: Rectangle {
        id: row

        required property int index
        required property string workloadId
        required property string name
        required property string kindLabel
        required property string group
        required property string workloadState
        required property string stateLabel
        required property bool canStart
        required property bool canStop
        required property bool canPause
        required property bool canResume
        required property bool canDisplay
        required property bool canConsole
        required property bool canForceStop
        property string confirming: ""
        required property string feedback
        required property string kind
        required property string instanceId

        width: list.width
        implicitHeight: content.implicitHeight + 2 * LavenderPalette.spacing
        radius: LavenderPalette.radius
        color: LavenderPalette.surfaceRaised

        Column {
            id: content
            anchors.fill: parent
            anchors.margins: LavenderPalette.spacing
            spacing: LavenderPalette.spacing / 2

            Row {
                spacing: LavenderPalette.spacing
                Rectangle {
                    objectName: "stateDot"
                    width: 10
                    height: 10
                    radius: 5
                    anchors.verticalCenter: parent.verticalCenter
                    color: row.workloadState === "running" ? LavenderPalette.ok
                         : row.workloadState === "paused" || row.workloadState === "suspended" ? LavenderPalette.caution
                         : row.workloadState === "crashed" ? LavenderPalette.danger
                         : LavenderPalette.textMuted
                }
                Label {
                    objectName: "nameLabel"
                    text: row.name
                    color: LavenderPalette.textPrimary
                    font.pixelSize: LavenderPalette.fontSizeTitle
                    font.bold: true
                }
            }
            Label {
                objectName: "detailLabel"
                text: row.kindLabel + " · " + row.stateLabel + (row.group.length > 0 ? " · " + row.group : "")
                color: LavenderPalette.textMuted
                font.pixelSize: LavenderPalette.fontSizeSmall
            }
            Label {
                objectName: "idLabel"
                width: parent.width
                wrapMode: Text.WrapAnywhere
                text: row.kind === "LIBVIRT_QEMU_SESSION" ? "VM ID " + row.instanceId : "Container " + row.instanceId.substring(0, 12)
                color: LavenderPalette.textMuted
                font.pixelSize: LavenderPalette.fontSizeSmall
            }
            Label {
                objectName: "feedbackLabel"
                visible: row.feedback.length > 0
                text: row.feedback + (row.feedback === "Shutdown not confirmed" ? ". The guest may be ignoring the request; Force stop powers it off." : "")
                color: row.feedback === "Stopped" ? LavenderPalette.ok
                     : row.feedback === "Unavailable" || row.feedback === "Shutdown not confirmed" ? LavenderPalette.caution
                     : LavenderPalette.textMuted
                font.pixelSize: LavenderPalette.fontSizeSmall
            }
            Flow {
                width: parent.width
                spacing: LavenderPalette.spacing / 2
                Button { objectName: "startButton"; text: "Start"; visible: row.canStart; onClicked: list.controller.perform(row.workloadId, "start") }
                Button { objectName: "stopButton"; text: "Stop"; visible: row.canStop; onClicked: list.controller.perform(row.workloadId, "stop") }
                Button { objectName: "pauseButton"; text: "Pause"; visible: row.canPause; onClicked: list.controller.perform(row.workloadId, "pause") }
                Button { objectName: "resumeButton"; text: "Resume"; visible: row.canResume; onClicked: list.controller.perform(row.workloadId, "resume") }
                Button { objectName: "displayButton"; text: "Display"; visible: row.canDisplay; onClicked: list.viewerRequested(row.workloadId, "display") }
                Button { objectName: "consoleButton"; text: "Console"; visible: row.canConsole; onClicked: list.viewerRequested(row.workloadId, "console") }
                Button { objectName: "isolationButton"; text: "Isolation"; onClicked: list.isolationRequested(row.workloadId) }
                Button { objectName: "forceStopButton"; text: "Force stop"; visible: row.canForceStop && row.confirming === ""; onClicked: row.confirming = "force" }
                Button { objectName: "removeButton"; text: "Remove from list"; visible: row.confirming === ""; onClicked: row.confirming = "remove" }
                Button { objectName: "deleteButton"; text: "Delete container\u2026"; visible: row.kind !== "LIBVIRT_QEMU_SESSION" && row.confirming === ""; onClicked: row.confirming = "delete" }
            }
            Label {
                objectName: "confirmLabel"
                visible: row.confirming !== ""
                width: parent.width
                wrapMode: Text.Wrap
                color: LavenderPalette.caution
                text: row.confirming === "delete"
                      ? "Delete " + row.name + "? This removes the container and everything stored inside it. Folders you shared with it are not touched. A running container must be stopped first. This cannot be undone. Type its name to confirm."
                      : row.confirming === "force"
                      ? "Force stop cuts the power to " + row.name + " without asking the guest to shut down. Unsaved work in the guest is lost and its disk may need a repair on the next start."
                      : "Remove " + row.name + " from this list? It is not deleted: " + (row.kind === "LIBVIRT_QEMU_SESSION" ? "the VM and its disks stay where they are" : "the container stays in Podman; use Delete container to remove it") + ". A VM's disks are never deleted from here."
            }
            TextField {
                id: deleteName
                objectName: "deleteNameField"
                visible: row.confirming === "delete"
                width: parent.width
                placeholderText: "Type " + row.name
            }
            Flow {
                visible: row.confirming !== ""
                width: parent.width
                spacing: LavenderPalette.spacing / 2
                Button {
                    objectName: "confirmButton"
                    text: row.confirming === "force" ? "Force stop" : row.confirming === "delete" ? "Delete container" : "Remove from list"
                    enabled: row.confirming !== "delete" || deleteName.text === row.name
                    onClicked: {
                        const what = row.confirming
                        const typed = deleteName.text
                        row.confirming = ""
                        deleteName.text = ""
                        if (what === "force") list.controller.forceStop(row.workloadId)
                        else if (what === "delete") list.controller.deleteContainer(row.workloadId, typed)
                        else list.controller.unenroll(row.workloadId)
                    }
                }
                Button { objectName: "cancelButton"; text: "Cancel"; onClicked: row.confirming = "" }
            }
        }
    }
}
