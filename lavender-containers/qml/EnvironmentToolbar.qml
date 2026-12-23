import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// The actions of the manager window, for the environment selected in the table (virt-manager's and Qubes Manager's toolbar).
// An action the environment cannot take now stays visible and disabled with the reason on hover, never hidden. The rarer and
// riskier ones (force stop, remove from the list, delete) sit under More and ask their question first, Cancel on the left.
ColumnLayout {
    id: bar

    property var controller
    /// Simple mode keeps the rarer actions under More (tracker #1016 section 1).
    readonly property bool simple: !controller || controller.uiMode === "simple"
    /// The workload id selected in the table; empty when nothing is.
    property string selectedId: ""
    /// Every selected environment. With more than one, Start, Shut Down and Pause act on each one that can.
    property var selectedIds: []
    readonly property bool several: selectedIds.length > 1
    signal detailsRequested(string workloadId)
    signal isolationRequested(string workloadId)
    signal createRequested()
    signal enrollRequested()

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
    /// The Delete key: ask to delete the selected environment.
    function askDelete() { if (has && !several) confirming = env.kind === "LIBVIRT_QEMU_SESSION" ? "deleteVm" : "delete" }
    function why(allowed, reason) { return !has ? "Select an environment first." : (allowed ? "" : reason) }
    function single(allowed, reason) { return several ? "Select one environment." : why(allowed, reason) }
    readonly property string unsupported: "Not available with this version of the environment service."

    /// Each selected environment that allows `role` (canStart, canStop, ...).
    function selectedWhere(role) {
        if (!controller) return []
        const ids = several ? selectedIds : (has ? [selectedId] : [])
        return ids.filter(id => !!controller.model.get(id)[role])
    }
    function performAll(role, action) { for (const id of selectedWhere(role)) controller.perform(id, action) }
    readonly property bool canStartAny: has && selectedWhereCount("canStart") > 0
    readonly property bool canStopAny: has && selectedWhereCount("canStop") > 0
    readonly property bool canPauseAny: has && selectedWhereCount("canPause") > 0
    readonly property bool allPaused: has && selectedWhereCount("canResume") === Math.max(1, selectedIds.length) && !canStartAny
    function selectedWhereCount(role) { env; selectedIds; return selectedWhere(role).length }

    spacing: LavenderPalette.spacing / 2

    Menu {
        id: contextMenu
        objectName: "contextMenu"
        // For several environments only the actions that make sense for all of them (tracker #1008 6.2.4).
        MenuItem { objectName: "ctxStart"; text: bar.several ? "Start All" : "Start"; enabled: bar.canStartAny; onTriggered: bar.performAll("canStart", "start") }
        MenuItem { objectName: "ctxResume"; visible: !bar.several; height: visible ? implicitHeight : 0; text: "Resume"; enabled: bar.has && bar.env.canResume; onTriggered: bar.controller.perform(bar.selectedId, "resume") }
        MenuItem { objectName: "ctxStop"; text: bar.several ? "Shut Down All" : "Shut Down"; enabled: bar.canStopAny; onTriggered: bar.performAll("canStop", "stop") }
        MenuItem { objectName: "ctxPause"; text: bar.several ? "Pause All" : "Pause"; enabled: bar.canPauseAny; onTriggered: bar.performAll("canPause", "pause") }
        MenuSeparator {}
        MenuItem { visible: !bar.several; height: visible ? implicitHeight : 0; text: "Display"; enabled: bar.has && bar.env.canDisplay; onTriggered: bar.controller.openViewer(bar.selectedId, "display") }
        MenuItem { visible: !bar.several; height: visible ? implicitHeight : 0; text: "Console"; enabled: bar.has && bar.env.canConsole; onTriggered: bar.controller.openViewer(bar.selectedId, "console") }
        MenuItem { visible: !bar.several; height: visible ? implicitHeight : 0; text: "Terminal"; enabled: bar.has && bar.env.canTerminal; onTriggered: bar.controller.openTerminal(bar.selectedId) }
        MenuItem { visible: !bar.several; height: visible ? implicitHeight : 0; text: "Settings"; onTriggered: bar.detailsRequested(bar.selectedId) }
        MenuSeparator {}
        MenuItem { objectName: "ctxCopyName"; visible: !bar.several; height: visible ? implicitHeight : 0; text: "Copy Name"; onTriggered: bar.controller.copyText(bar.env.name) }
        MenuItem { objectName: "ctxCopyId"; visible: !bar.several; height: visible ? implicitHeight : 0; text: "Copy Id"; onTriggered: bar.controller.copyText(bar.selectedId) }
        MenuSeparator {}
        MenuItem { visible: !bar.several; height: visible ? implicitHeight : 0; text: "What it can reach"; onTriggered: bar.isolationRequested(bar.selectedId) }
        MenuItem { visible: !bar.several; height: visible ? implicitHeight : 0; text: "Unenrol…"; onTriggered: bar.confirming = "remove" }
        MenuItem { visible: !bar.several; height: visible ? implicitHeight : 0; text: "Delete…"; onTriggered: bar.askDelete() }
        MenuItem { visible: !bar.several; height: visible ? implicitHeight : 0; text: "Force Stop…"; enabled: bar.has && bar.env.canForceStop; onTriggered: bar.confirming = "force" }
    }

    // The page's keys (6.15): Ctrl+R start, Ctrl+E shut down, Ctrl+P pause, Ctrl+T terminal.
    Shortcut { sequence: "Ctrl+R"; enabled: bar.visible && (bar.canStartAny || bar.allPaused); onActivated: bar.allPaused ? bar.performAll("canResume", "resume") : bar.performAll("canStart", "start") }
    Shortcut { sequence: "Ctrl+E"; enabled: bar.visible && bar.canStopAny; onActivated: bar.performAll("canStop", "stop") }
    Shortcut { sequence: "Ctrl+P"; enabled: bar.visible && bar.canPauseAny; onActivated: bar.performAll("canPause", "pause") }
    Shortcut { sequence: "Ctrl+T"; enabled: bar.visible && bar.has && !bar.several && bar.env.canTerminal; onActivated: bar.controller.openTerminal(bar.selectedId) }

    RowLayout {
        Layout.fillWidth: true
        spacing: 0
        ToolButton {
            id: newButton
            objectName: "toolbarNew"
            text: "New"
            icon.name: "list-add"
            ToolTip.visible: hovered
            ToolTip.text: "New environment (Ctrl+N)"
            onClicked: newMenu.open()
            Menu {
                id: newMenu
                y: newButton.height
                MenuItem { objectName: "menuNewEnvironment"; text: "New Environment"; onTriggered: bar.createRequested() }
                MenuItem { text: "New Disposable…"; enabled: false; ToolTip.visible: hovered; ToolTip.text: bar.unsupported }
                MenuItem { text: "New Template…"; enabled: false; ToolTip.visible: hovered; ToolTip.text: bar.unsupported }
                MenuItem { text: "New Service Environment…"; enabled: false; ToolTip.visible: hovered; ToolTip.text: bar.unsupported }
                MenuSeparator {}
                MenuItem { objectName: "menuEnrol"; text: "Enrol Existing…"; onTriggered: bar.enrollRequested() }
                MenuItem { text: "Restore From Backup…"; enabled: false; ToolTip.visible: hovered; ToolTip.text: bar.unsupported }
            }
        }
        ToolSeparator {}
        ToolButton {
            objectName: "toolbarStart"
            text: bar.allPaused ? "Resume" : "Start"
            icon.name: "media-playback-start"
            enabled: bar.canStartAny || bar.allPaused
            ToolTip.visible: hovered
            ToolTip.text: enabled ? (bar.allPaused ? "Resume (Ctrl+R)" : "Start (Ctrl+R)") : bar.why(false, bar.several ? "None of the selected environments can be started now." : "It is already running or cannot be started now.")
            onClicked: bar.allPaused ? bar.performAll("canResume", "resume") : bar.performAll("canStart", "start")
        }
        ToolButton {
            objectName: "toolbarStop"
            text: "Shut Down"
            icon.name: "system-shutdown"
            enabled: bar.canStopAny
            ToolTip.visible: hovered
            ToolTip.text: enabled ? "Shut down (Ctrl+E)" : bar.why(false, bar.several ? "None of the selected environments is running." : "It is not running.")
            onClicked: bar.performAll("canStop", "stop")
        }
        ToolButton {
            objectName: "toolbarPause"
            text: "Pause"
            icon.name: "media-playback-pause"
            visible: !bar.allPaused && !bar.simple
            enabled: bar.canPauseAny
            ToolTip.visible: hovered
            ToolTip.text: enabled ? "Pause (Ctrl+P)" : bar.why(false, "Only a running environment that supports it can be paused.")
            onClicked: bar.performAll("canPause", "pause")
        }
        ToolButton {
            objectName: "toolbarResume"
            text: "Resume"
            visible: false
            onClicked: bar.performAll("canResume", "resume")
        }
        ToolSeparator {}
        ToolButton {
            objectName: "toolbarDisplay"
            text: "Display"
            enabled: !bar.several && bar.has && bar.env.canDisplay
            ToolTip.visible: hovered && !enabled
            ToolTip.text: bar.single(bar.has && bar.env.canDisplay, "It has no display to show now.")
            onClicked: bar.controller.openViewer(bar.selectedId, "display")
        }
        ToolButton {
            objectName: "toolbarConsole"
            text: "Console"
            enabled: !bar.several && bar.has && bar.env.canConsole
            ToolTip.visible: hovered && !enabled
            ToolTip.text: bar.single(bar.has && bar.env.canConsole, "It has no console to open now.")
            onClicked: bar.controller.openViewer(bar.selectedId, "console")
        }
        ToolButton {
            objectName: "toolbarTerminal"
            text: "Terminal"
            enabled: !bar.several && bar.has && bar.env.canTerminal
            ToolTip.visible: hovered && !enabled
            ToolTip.text: bar.single(bar.has && bar.env.canTerminal, "A terminal opens in a running container.")
            onClicked: bar.controller.openTerminal(bar.selectedId)
        }
        ToolSeparator {}
        ToolButton {
            objectName: "toolbarDetails"
            text: "Settings"
            icon.name: "configure"
            enabled: bar.has && !bar.several
            ToolTip.visible: hovered && !enabled
            ToolTip.text: bar.single(true, "")
            onClicked: bar.detailsRequested(bar.selectedId)
        }
        ToolButton {
            objectName: "toolbarClone"
            text: "Clone…"
            icon.name: "edit-copy"
            enabled: false
            ToolTip.visible: hovered
            ToolTip.text: bar.unsupported
        }
        ToolButton {
            objectName: "toolbarSnapshot"
            text: "Snapshot"
            icon.name: "camera-photo"
            enabled: false
            ToolTip.visible: hovered
            ToolTip.text: bar.unsupported
        }
        ToolButton {
            id: moreButton
            objectName: "toolbarMore"
            text: "More"
            enabled: bar.has && !bar.several
            onClicked: moreMenu.open()
            Menu {
                id: moreMenu
                y: moreButton.height
                MenuItem { objectName: "menuIsolation"; text: "What it can reach"; onTriggered: bar.isolationRequested(bar.selectedId) }
                MenuItem {
                    objectName: "menuPause"
                    visible: bar.simple && !bar.allPaused
                    height: visible ? implicitHeight : 0
                    text: "Pause"
                    enabled: bar.canPauseAny
                    onTriggered: bar.performAll("canPause", "pause")
                }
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
                      ? "Delete " + bar.env.name + "? This removes the container and everything stored inside it" + (bar.env.kind === "INTEGRATED_CONTAINER" ? ", and the apps it added to your desktop menu" : "") + ". Folders you shared with it are not touched. A running container must be stopped first. This cannot be undone. Type its name to confirm."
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
