import QtQuick
import QtQuick.Controls
import com.oniimediaworks.rainbow.ui as RUi

// One row per workload: name, kind and state, and only the actions the daemon offered for that state.
ListView {
    id: list

    property var controller
    signal isolationRequested(string workloadId)
    signal viewerRequested(string workloadId, string which)
    signal detailsRequested(string workloadId)

    /// Narrow to what matches, and keep like with like together: "none", "group", "kind" or "state".
    property string query: ""
    property string groupBy: "none"

    objectName: "workloadList"
    // A list that is not showing keeps no rows, so a hidden copy never answers for the one on screen.
    model: controller && list.visible ? controller.filteredModel : null
    spacing: LavenderPalette.spacing
    clip: true

    Binding { target: list.controller ? list.controller.filteredModel : null; property: "query"; value: list.query }
    Binding { target: list.controller ? list.controller.filteredModel : null; property: "groupBy"; value: list.groupBy }

    section.property: list.groupBy === "none" ? "" : "sectionLabel"
    section.criteria: ViewSection.FullString
    section.delegate: Label {
        required property string section
        objectName: "sectionHeader"
        width: list.width
        topPadding: LavenderPalette.spacing / 2
        text: section
        color: LavenderPalette.textMuted
        font.pixelSize: LavenderPalette.fontSizeSmall
        font.bold: true
        font.capitalization: Font.AllUppercase
    }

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
        // Which question the row is asking ("force", "remove", "delete", "deleteVm"), and whether the rarer actions are showing.
        property string confirming: ""
        property bool more: false
        // The result line's Force stop button asks this row's question, the same one More > Force stop opens.
        readonly property bool forceAsked: !!list.controller && list.controller.forceStopAsked === row.workloadId
        onForceAskedChanged: if (forceAsked) { row.more = true; row.confirming = "force"; list.controller.clearForceStopAsked() }
        onConfirmingChanged: if (confirming !== "") list.positionViewAtIndex(index, ListView.Contain)
        required property string feedback
        required property string kind
        readonly property bool isVm: kind === "LIBVIRT_QEMU_SESSION" || kind === "LIBVIRT_QEMU_SYSTEM"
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
                // Status is a shape and a word, never color alone; the word is in the line below.
                Label {
                    objectName: "stateDot"
                    anchors.verticalCenter: parent.verticalCenter
                    text: row.workloadState === "running" ? "\u25cf" : row.workloadState === "paused" || row.workloadState === "suspended" ? "\u25d0"
                          : row.workloadState === "crashed" ? "\u2715" : "\u25cb"
                    color: row.workloadState === "running" ? LavenderPalette.ok
                         : row.workloadState === "paused" || row.workloadState === "suspended" ? LavenderPalette.caution
                         : row.workloadState === "crashed" ? LavenderPalette.danger
                         : LavenderPalette.textPrimary
                    Accessible.ignored: true
                }
                Label {
                    objectName: "nameLabel"
                    text: row.name
                    textFormat: Text.PlainText
                    color: LavenderPalette.textPrimary
                    font.pixelSize: LavenderPalette.fontSizeTitle
                    font.bold: true
                }
            }
            Label {
                objectName: "detailLabel"
                text: row.kindLabel + " \u00b7 " + row.stateLabel + (row.group.length > 0 ? " \u00b7 " + row.group : "")
                color: LavenderPalette.textMuted
                font.pixelSize: LavenderPalette.fontSizeSmall
            }
            Label {
                objectName: "idLabel"
                width: parent.width
                wrapMode: Text.WrapAnywhere
                text: row.kind === "LIBVIRT_QEMU_SESSION" ? "VM ID " + row.instanceId
                    : row.kind === "LIBVIRT_QEMU_SYSTEM" ? "VM ID " + row.instanceId + " (qemu:///system)" : "Container " + row.instanceId.substring(0, 12)
                color: LavenderPalette.textMuted
                font.pixelSize: LavenderPalette.fontSizeSmall
            }
            Label {
                objectName: "feedbackLabel"
                visible: row.feedback.length > 0
                width: parent.width
                wrapMode: Text.Wrap
                text: row.feedback + (row.feedback === "Shutdown not confirmed" ? ". The guest may be ignoring the request; Force stop powers it off." : "")
                color: row.feedback === "Stopped" ? LavenderPalette.ok
                     : row.feedback === "Unavailable" || row.feedback === "Shutdown not confirmed" ? LavenderPalette.caution
                     : LavenderPalette.textMuted
                font.pixelSize: LavenderPalette.fontSizeSmall
            }
            // The job of the row: at most the state changes, the viewers and More. Everything rarer is behind More.
            Flow {
                visible: row.confirming === ""
                width: parent.width
                spacing: LavenderPalette.spacing / 2
                Button { objectName: "startButton"; text: "Start"; visible: row.canStart; onClicked: list.controller.perform(row.workloadId, "start") }
                Button { objectName: "stopButton"; text: "Stop"; visible: row.canStop; onClicked: list.controller.perform(row.workloadId, "stop") }
                Button { objectName: "pauseButton"; text: "Pause"; visible: row.canPause; onClicked: list.controller.perform(row.workloadId, "pause") }
                Button { objectName: "resumeButton"; text: "Resume"; visible: row.canResume; onClicked: list.controller.perform(row.workloadId, "resume") }
                Button { objectName: "displayButton"; text: "Display"; visible: row.canDisplay; onClicked: list.viewerRequested(row.workloadId, "display") }
                Button { objectName: "consoleButton"; text: "Console"; visible: row.canConsole; onClicked: list.viewerRequested(row.workloadId, "console") }
                Button { objectName: "detailsButton"; text: "Details"; onClicked: list.detailsRequested(row.workloadId) }
                Button { objectName: "moreButton"; text: row.more ? "Fewer" : "More"; onClicked: row.more = !row.more }
            }
            Flow {
                visible: row.more && row.confirming === ""
                width: parent.width
                spacing: LavenderPalette.spacing / 2
                Button { objectName: "isolationButton"; text: "Isolation"; onClicked: list.isolationRequested(row.workloadId) }
                Button { objectName: "forceStopButton"; text: "Force stop"; visible: row.canForceStop; onClicked: row.confirming = "force" }
                Button { objectName: "removeButton"; text: "Remove from list"; onClicked: row.confirming = "remove" }
                Button { objectName: "deleteButton"; text: "Delete container\u2026"; visible: !row.isVm; onClicked: row.confirming = "delete" }
                Button { objectName: "deleteVmButton"; text: "Delete VM\u2026"; visible: row.isVm; onClicked: row.confirming = "deleteVm" }
            }
            // A question: what changes, what we recommend, Cancel on the left and the risky button on the right.
            Column {
                visible: row.confirming !== ""
                width: parent.width
                spacing: LavenderPalette.spacing / 2
                Label {
                    objectName: "confirmLabel"
                    width: parent.width
                    wrapMode: Text.Wrap
                    color: LavenderPalette.caution
                    text: row.confirming === "delete"
                          ? "Delete " + row.name + "? This removes the container and everything stored inside it. Folders you shared with it are not touched. A running container must be stopped first. This cannot be undone. Type its name to confirm."
                          : row.confirming === "deleteVm"
                          ? "Delete " + row.name + "? The VM is removed from libvirt and from this list. A running VM must be stopped first. Its disks are kept unless you choose to delete them below."
                          : row.confirming === "force"
                          ? "Force stop cuts the power to " + row.name + " without asking the guest to shut down. Unsaved work in the guest is lost and its disk may need a repair on the next start."
                          : "Remove " + row.name + " from this list? It is not deleted: " + (row.isVm ? "the VM and its disks stay where they are" : "the container stays in Podman; use Delete container to remove it") + ". A VM's disks are never deleted from here."
                }
                Label {
                    objectName: "recommendLabel"
                    visible: row.confirming !== "remove"
                    text: "We recommend Cancel."
                    color: LavenderPalette.danger
                }
                RUi.CheckBox {
                    id: deleteDisks
                    objectName: "deleteDisksCheck"
                    visible: row.confirming === "deleteVm"
                    text: "Also delete the disk files this page created. This cannot be undone."
                }
                TextField {
                    id: deleteName
                    objectName: "deleteNameField"
                    visible: row.confirming === "delete" || (row.confirming === "deleteVm" && deleteDisks.checked)
                    width: parent.width
                    placeholderText: "Type " + row.name
                }
                Flow {
                    width: parent.width
                    spacing: LavenderPalette.spacing / 2
                    Button {
                        objectName: "cancelButton"
                        text: "Cancel"
                        focus: true
                        onClicked: { row.confirming = ""; deleteName.text = ""; deleteDisks.checked = false }
                    }
                    Button {
                        objectName: "confirmButton"
                        text: row.confirming === "force" ? "Force stop"
                              : row.confirming === "delete" ? "Delete container"
                              : row.confirming === "deleteVm" ? (deleteDisks.checked ? "Delete VM and its disks" : "Delete VM, keep its disks")
                              : "Remove from list"
                        enabled: (row.confirming !== "delete" && !(row.confirming === "deleteVm" && deleteDisks.checked)) || deleteName.text === row.name
                        onClicked: {
                            const what = row.confirming
                            const typed = deleteName.text
                            const withDisks = deleteDisks.checked
                            row.confirming = ""
                            deleteName.text = ""
                            deleteDisks.checked = false
                            row.more = false
                            if (what === "force") list.controller.forceStop(row.workloadId)
                            else if (what === "delete") list.controller.deleteContainer(row.workloadId, typed)
                            else if (what === "deleteVm") list.controller.deleteVm(row.workloadId, withDisks, typed)
                            else list.controller.unenroll(row.workloadId)
                        }
                    }
                }
            }
        }
    }
}
