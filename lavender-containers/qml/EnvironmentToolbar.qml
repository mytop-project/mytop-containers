import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import com.oniimediaworks.rainbow.ui as RUi

// The actions for the environment (or environments) selected in the navigator, shown under the selected-environment header
// (virt-manager's and Qubes Manager's toolbar, kept to what applies now). The primary action is Start, Resume or Shut Down;
// Start and Shut Down stay visible and disabled with the reason on hover, while Display, Console and Terminal appear only when
// the environment really has them. Everything rarer sits under More, where an action that cannot run now stays listed with its
// reason. Force stop, remove from the list and delete ask their question first, Cancel on the left.
ColumnLayout {
    id: bar

    property var controller
    /// Simple mode keeps the rarer actions under More (tracker #1016 section 1).
    readonly property bool simple: !controller || controller.uiMode === "simple"
    /// The workload id selected in the navigator; empty when nothing is.
    property string selectedId: ""
    /// Every selected environment. With more than one, Start, Shut Down and Pause act on each one that can.
    property var selectedIds: []
    readonly property bool several: selectedIds.length > 1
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
    /// The Delete key: ask to delete the selected environment.
    readonly property bool isVm: has && (env.kind === "LIBVIRT_QEMU_SESSION" || env.kind === "LIBVIRT_QEMU_SYSTEM")
    function askDelete() { if (has && !several) confirming = isVm ? "deleteVm" : "delete" }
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
    readonly property bool displayAvailable: !several && has && !!env.canDisplay
    readonly property bool consoleAvailable: !several && has && !!env.canConsole
    readonly property bool terminalAvailable: !several && has && !!env.canTerminal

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
        MenuItem { visible: !bar.several; height: visible ? implicitHeight : 0; text: "Unenroll…"; onTriggered: bar.confirming = "remove" }
        MenuItem { visible: !bar.several; height: visible ? implicitHeight : 0; text: "Delete…"; onTriggered: bar.askDelete() }
        MenuItem { visible: !bar.several; height: visible ? implicitHeight : 0; text: "Force Stop…"; enabled: bar.has && bar.env.canForceStop; onTriggered: bar.confirming = "force" }
    }

    // The page's keys (6.15): Ctrl+R start, Ctrl+E shut down, Ctrl+P pause, Ctrl+T terminal.
    Shortcut { sequence: "Ctrl+R"; enabled: bar.visible && (bar.canStartAny || bar.allPaused); onActivated: bar.allPaused ? bar.performAll("canResume", "resume") : bar.performAll("canStart", "start") }
    Shortcut { sequence: "Ctrl+E"; enabled: bar.visible && bar.canStopAny; onActivated: bar.performAll("canStop", "stop") }
    Shortcut { sequence: "Ctrl+P"; enabled: bar.visible && bar.canPauseAny; onActivated: bar.performAll("canPause", "pause") }
    Shortcut { sequence: "Ctrl+T"; enabled: bar.visible && bar.has && !bar.several && bar.env.canTerminal; onActivated: bar.controller.openTerminal(bar.selectedId) }

    Flow {
        objectName: "environmentActions"
        Layout.fillWidth: true
        spacing: LavenderPalette.spacing / 2
        // Start or Resume, the one primary action; Shut Down beside it.
        Button {
            objectName: "toolbarStart"
            text: bar.allPaused ? "Resume" : "Start"
            icon.name: "media-playback-start"
            highlighted: enabled
            visible: bar.canStartAny || bar.allPaused || !bar.has
            enabled: bar.canStartAny || bar.allPaused
            Accessible.description: ToolTip.text
            ToolTip.visible: hovered
            ToolTip.text: enabled ? (bar.allPaused ? "Resume (Ctrl+R)" : "Start (Ctrl+R)") : bar.why(false, bar.several ? "None of the selected environments can be started now." : "It is already running or cannot be started now.")
            onClicked: bar.allPaused ? bar.performAll("canResume", "resume") : bar.performAll("canStart", "start")
        }
        // Only what this environment really has: a display, a console, a terminal. Their reasons are under More.
        Button {
            objectName: "toolbarDisplay"
            text: "Display"
            icon.name: "video-display"
            highlighted: bar.displayAvailable && !bar.canStartAny && !bar.allPaused
            visible: bar.displayAvailable
            enabled: bar.displayAvailable
            onClicked: bar.controller.openViewer(bar.selectedId, "display")
        }
        Button {
            objectName: "toolbarConsole"
            text: "Console"
            icon.name: "utilities-terminal"
            visible: bar.consoleAvailable
            enabled: bar.consoleAvailable
            onClicked: bar.controller.openViewer(bar.selectedId, "console")
        }
        Button {
            objectName: "toolbarTerminal"
            text: "Terminal"
            icon.name: "utilities-terminal"
            highlighted: bar.terminalAvailable && !bar.displayAvailable && !bar.canStartAny && !bar.allPaused
            visible: bar.terminalAvailable
            enabled: bar.terminalAvailable
            ToolTip.visible: hovered && !enabled
            ToolTip.text: bar.single(bar.has && bar.env.canTerminal, "A terminal opens in a running container.")
            onClicked: bar.controller.openTerminal(bar.selectedId)
        }
        Button {
            objectName: "toolbarStop"
            text: "Shut Down"
            icon.name: "system-shutdown"
            visible: bar.canStopAny || !bar.has
            enabled: bar.canStopAny
            Accessible.description: ToolTip.text
            ToolTip.visible: hovered
            ToolTip.text: enabled ? "Shut down (Ctrl+E)" : bar.why(false, bar.several ? "None of the selected environments is running." : "It is not running.")
            onClicked: bar.performAll("canStop", "stop")
        }
        Button {
            objectName: "toolbarPause"
            text: "Pause"
            icon.name: "media-playback-pause"
            // Offered when it can be used; in Simple mode it lives under More.
            visible: !bar.simple && !bar.allPaused && bar.canPauseAny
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
        ToolButton {
            objectName: "toolbarDetails"
            text: "Settings"
            icon.name: "configure"
            visible: !bar.several
            enabled: bar.has && !bar.several
            ToolTip.visible: hovered && !enabled
            ToolTip.text: bar.single(true, "")
            onClicked: bar.detailsRequested(bar.selectedId)
        }
        ToolButton {
            id: moreButton
            objectName: "toolbarMore"
            text: "More"
            icon.name: "overflow-menu"
            visible: !bar.several
            enabled: bar.has && !bar.several
            Accessible.name: "More actions"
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
                // The ways in that are not available now stay listed, with why.
                MenuSeparator { visible: !bar.displayAvailable || !bar.consoleAvailable || !bar.terminalAvailable }
                MenuItem {
                    objectName: "menuDisplay"
                    visible: !bar.displayAvailable
                    height: visible ? implicitHeight : 0
                    text: "Open display"
                    enabled: false
                    ToolTip.visible: hovered
                    ToolTip.text: "It has no display to show now."
                }
                MenuItem {
                    objectName: "menuConsole"
                    visible: !bar.consoleAvailable
                    height: visible ? implicitHeight : 0
                    text: "Open console"
                    enabled: false
                    ToolTip.visible: hovered
                    ToolTip.text: "It has no console to open now."
                }
                MenuItem {
                    objectName: "menuTerminal"
                    visible: !bar.terminalAvailable
                    height: visible ? implicitHeight : 0
                    text: "Open terminal"
                    enabled: false
                    ToolTip.visible: hovered
                    ToolTip.text: "A terminal opens in a running container."
                }
                MenuSeparator {}
                MenuItem { objectName: "menuCopyName"; text: "Copy name"; onTriggered: bar.controller.copyText(bar.env.name) }
                MenuItem { objectName: "menuCopyId"; text: "Copy id"; onTriggered: bar.controller.copyText(bar.selectedId) }
                MenuItem { objectName: "menuForce"; text: "Force stop…"; enabled: bar.has && bar.env.canForceStop; onTriggered: bar.confirming = "force" }
                MenuSeparator {}
                MenuItem { objectName: "toolbarClone"; text: "Clone…"; enabled: false; ToolTip.visible: hovered; ToolTip.text: bar.unsupported }
                MenuItem { objectName: "toolbarSnapshot"; text: "Snapshot…"; enabled: false; ToolTip.visible: hovered; ToolTip.text: bar.unsupported }
                MenuSeparator {}
                MenuItem { objectName: "menuRemove"; text: "Remove from list…"; onTriggered: bar.confirming = "remove" }
                MenuItem {
                    objectName: "menuDelete"
                    text: bar.isVm ? "Delete VM…" : "Delete container…"
                    onTriggered: bar.confirming = bar.isVm ? "deleteVm" : "delete"
                }
            }
        }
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
                      : "Remove " + bar.env.name + " from this list? It is not deleted: " + (bar.isVm ? "the VM and its disks stay where they are" : "the container stays in Podman; use Delete container to remove it") + ". A VM's disks are never deleted from here."
            }
            Label {
                objectName: "recommendLabel"
                visible: bar.confirming !== "remove"
                text: "We recommend Cancel."
                color: LavenderPalette.danger
            }
            RUi.CheckBox {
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
