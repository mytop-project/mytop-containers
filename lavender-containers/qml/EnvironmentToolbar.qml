import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// The actions of the manager window, for the environment selected in the table (virt-manager's and Qubes Manager's toolbar).
// An action the environment cannot take now stays visible and disabled with the reason on hover, never hidden. The rarer and
// riskier ones (force stop, remove from the list, delete) sit under More and ask their question first, Cancel on the left.
ColumnLayout {
    id: bar

    property var controller
    /// The workload id selected in the table; empty when nothing is.
    property string selectedId: ""
    signal detailsRequested(string workloadId)
    signal isolationRequested(string workloadId)

    /// The row as the list holds it, kept current while it is selected.
    property var env: ({})
    readonly property bool has: !!env && env.workloadId !== undefined
    /// Which question is open: "", "force", "remove", "delete" or "deleteVm".
    property string confirming: ""

    function refreshEnv() { env = (controller && selectedId.length > 0) ? controller.model.get(selectedId) : ({}) }
    onSelectedIdChanged: { confirming = ""; refreshEnv() }
    onControllerChanged: refreshEnv()
    Connections {
        target: bar.controller ? bar.controller.model : null
        function onDataChanged() { bar.refreshEnv() }
        function onModelReset() { bar.refreshEnv() }
        function onRowsInserted() { bar.refreshEnv() }
        function onRowsRemoved() { bar.refreshEnv() }
    }
    // A result line's "Force stop" button asks this question for the selected environment.
    readonly property bool forceAsked: !!controller && has && controller.forceStopAsked === env.workloadId
    onForceAskedChanged: if (forceAsked) { confirming = "force"; controller.clearForceStopAsked() }

    /// Opens the actions at the pointer (right click on a row).
    function openMenu() { if (has) contextMenu.popup() }
    function why(allowed, reason) { return !has ? "Select an environment first." : (allowed ? "" : reason) }

    spacing: LavenderPalette.spacing / 2

    Menu {
        id: contextMenu
        objectName: "contextMenu"
        MenuItem { text: "Start"; enabled: bar.has && bar.env.canStart; onTriggered: bar.controller.perform(bar.selectedId, "start") }
        MenuItem { text: "Shut down"; enabled: bar.has && bar.env.canStop; onTriggered: bar.controller.perform(bar.selectedId, "stop") }
        MenuItem { text: "Pause"; enabled: bar.has && bar.env.canPause; onTriggered: bar.controller.perform(bar.selectedId, "pause") }
        MenuItem { text: "Resume"; enabled: bar.has && bar.env.canResume; onTriggered: bar.controller.perform(bar.selectedId, "resume") }
        MenuSeparator {}
        MenuItem { text: "Display"; enabled: bar.has && bar.env.canDisplay; onTriggered: bar.controller.openViewer(bar.selectedId, "display") }
        MenuItem { text: "Console"; enabled: bar.has && bar.env.canConsole; onTriggered: bar.controller.openViewer(bar.selectedId, "console") }
        MenuItem { text: "Terminal"; enabled: bar.has && bar.env.canTerminal; onTriggered: bar.controller.openTerminal(bar.selectedId) }
        MenuItem { text: "Settings"; onTriggered: bar.detailsRequested(bar.selectedId) }
        MenuSeparator {}
        MenuItem { text: "What it can reach"; onTriggered: bar.isolationRequested(bar.selectedId) }
        MenuItem { text: "Force stop…"; enabled: bar.has && bar.env.canForceStop; onTriggered: bar.confirming = "force" }
        MenuItem { text: "Remove from list…"; onTriggered: bar.confirming = "remove" }
        MenuItem { text: bar.has && bar.env.kind === "LIBVIRT_QEMU_SESSION" ? "Delete VM…" : "Delete container…"; onTriggered: bar.confirming = bar.env.kind === "LIBVIRT_QEMU_SESSION" ? "deleteVm" : "delete" }
    }

    RowLayout {
        Layout.fillWidth: true
        spacing: 0
        ToolButton {
            objectName: "toolbarStart"
            text: "Start"
            enabled: bar.has && bar.env.canStart
            ToolTip.visible: hovered && !enabled
            ToolTip.text: bar.why(bar.has && bar.env.canStart, "It is already running or cannot be started now.")
            onClicked: bar.controller.perform(bar.selectedId, "start")
        }
        ToolButton {
            objectName: "toolbarStop"
            text: "Shut down"
            enabled: bar.has && bar.env.canStop
            ToolTip.visible: hovered && !enabled
            ToolTip.text: bar.why(bar.has && bar.env.canStop, "It is not running.")
            onClicked: bar.controller.perform(bar.selectedId, "stop")
        }
        ToolButton {
            objectName: "toolbarPause"
            text: "Pause"
            visible: !bar.has || !bar.env.canResume
            enabled: bar.has && bar.env.canPause
            ToolTip.visible: hovered && !enabled
            ToolTip.text: bar.why(bar.has && bar.env.canPause, "Only a running environment that supports it can be paused.")
            onClicked: bar.controller.perform(bar.selectedId, "pause")
        }
        ToolButton {
            objectName: "toolbarResume"
            text: "Resume"
            visible: bar.has && bar.env.canResume
            onClicked: bar.controller.perform(bar.selectedId, "resume")
        }
        ToolSeparator {}
        ToolButton {
            objectName: "toolbarDisplay"
            text: "Display"
            enabled: bar.has && bar.env.canDisplay
            ToolTip.visible: hovered && !enabled
            ToolTip.text: bar.why(bar.has && bar.env.canDisplay, "It has no display to show now.")
            onClicked: bar.controller.openViewer(bar.selectedId, "display")
        }
        ToolButton {
            objectName: "toolbarConsole"
            text: "Console"
            enabled: bar.has && bar.env.canConsole
            ToolTip.visible: hovered && !enabled
            ToolTip.text: bar.why(bar.has && bar.env.canConsole, "It has no console to open now.")
            onClicked: bar.controller.openViewer(bar.selectedId, "console")
        }
        ToolButton {
            objectName: "toolbarTerminal"
            text: "Terminal"
            enabled: bar.has && bar.env.canTerminal
            ToolTip.visible: hovered && !enabled
            ToolTip.text: bar.why(bar.has && bar.env.canTerminal, "A terminal opens in a running container.")
            onClicked: bar.controller.openTerminal(bar.selectedId)
        }
        ToolSeparator {}
        ToolButton {
            objectName: "toolbarDetails"
            text: "Settings"
            enabled: bar.has
            ToolTip.visible: hovered && !enabled
            ToolTip.text: "Select an environment first."
            onClicked: bar.detailsRequested(bar.selectedId)
        }
        ToolButton {
            id: moreButton
            objectName: "toolbarMore"
            text: "More"
            enabled: bar.has
            onClicked: moreMenu.open()
            Menu {
                id: moreMenu
                y: moreButton.height
                MenuItem { objectName: "menuIsolation"; text: "What it can reach"; onTriggered: bar.isolationRequested(bar.selectedId) }
                MenuItem { objectName: "menuForce"; text: "Force stop…"; enabled: bar.has && bar.env.canForceStop; onTriggered: bar.confirming = "force" }
                MenuSeparator {}
                MenuItem { objectName: "menuRemove"; text: "Remove from list…"; onTriggered: bar.confirming = "remove" }
                MenuItem {
                    objectName: "menuDelete"
                    text: bar.has && bar.env.kind === "LIBVIRT_QEMU_SESSION" ? "Delete VM…" : "Delete container…"
                    onTriggered: bar.confirming = bar.env.kind === "LIBVIRT_QEMU_SESSION" ? "deleteVm" : "delete"
                }
            }
        }
        Item { Layout.fillWidth: true }
    }

    // A question: what changes, what we recommend, Cancel on the left and the risky button on the right.
    Rectangle {
        objectName: "confirmBar"
        visible: bar.confirming !== "" && bar.has
        Layout.fillWidth: true
        implicitHeight: question.implicitHeight + 2 * LavenderPalette.spacing
        color: LavenderPalette.surfaceRaised
        radius: LavenderPalette.radius
        ColumnLayout {
            id: question
            anchors.fill: parent
            anchors.margins: LavenderPalette.spacing
            spacing: LavenderPalette.spacing / 2
            Label {
                objectName: "confirmLabel"
                Layout.fillWidth: true
                wrapMode: Text.Wrap
                color: LavenderPalette.caution
                text: !bar.has ? "" : bar.confirming === "delete"
                      ? "Delete " + bar.env.name + "? This removes the container and everything stored inside it. Folders you shared with it are not touched. A running container must be stopped first. This cannot be undone. Type its name to confirm."
                      : bar.confirming === "deleteVm"
                      ? "Delete " + bar.env.name + "? The VM is removed from libvirt and from this list. A running VM must be stopped first. Its disks are kept unless you choose to delete them below."
                      : bar.confirming === "force"
                      ? "Force stop cuts the power to " + bar.env.name + " without asking the guest to shut down. Unsaved work in the guest is lost and its disk may need a repair on the next start."
                      : "Remove " + bar.env.name + " from this list? It is not deleted: " + (bar.env.kind === "LIBVIRT_QEMU_SESSION" ? "the VM and its disks stay where they are" : "the container stays in Podman; use Delete container to remove it") + ". A VM's disks are never deleted from here."
            }
            Label {
                objectName: "recommendLabel"
                visible: bar.confirming !== "remove"
                text: "We recommend Cancel."
                color: LavenderPalette.danger
            }
            LavenderCheckBox {
                id: deleteDisks
                objectName: "deleteDisksCheck"
                visible: bar.confirming === "deleteVm"
                text: "Also delete the disk files this page created. This cannot be undone."
            }
            TextField {
                id: deleteName
                objectName: "deleteNameField"
                visible: bar.confirming === "delete" || (bar.confirming === "deleteVm" && deleteDisks.checked)
                Layout.fillWidth: true
                placeholderText: bar.has ? "Type " + bar.env.name : ""
            }
            RowLayout {
                spacing: LavenderPalette.spacing / 2
                Button {
                    objectName: "cancelButton"
                    text: "Cancel"
                    focus: true
                    onClicked: { bar.confirming = ""; deleteName.text = ""; deleteDisks.checked = false }
                }
                Button {
                    objectName: "confirmButton"
                    text: bar.confirming === "force" ? "Force stop"
                          : bar.confirming === "delete" ? "Delete container"
                          : bar.confirming === "deleteVm" ? (deleteDisks.checked ? "Delete VM and its disks" : "Delete VM, keep its disks")
                          : "Remove from list"
                    enabled: (bar.confirming !== "delete" && !(bar.confirming === "deleteVm" && deleteDisks.checked)) || (bar.has && deleteName.text === bar.env.name)
                    onClicked: {
                        const what = bar.confirming
                        const typed = deleteName.text
                        const withDisks = deleteDisks.checked
                        const id = bar.selectedId
                        bar.confirming = ""
                        deleteName.text = ""
                        deleteDisks.checked = false
                        if (what === "force") bar.controller.forceStop(id)
                        else if (what === "delete") bar.controller.deleteContainer(id, typed)
                        else if (what === "deleteVm") bar.controller.deleteVm(id, withDisks, typed)
                        else bar.controller.unenroll(id)
                    }
                }
                Item { Layout.fillWidth: true }
            }
        }
    }
}
