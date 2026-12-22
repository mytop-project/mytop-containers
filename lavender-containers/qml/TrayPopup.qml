import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// The panel applet's popup (tracker #1008 7.3): the running environments with their default way in and Shut Down, the
// stopped ones under Start…, devices once the service lists them, and Open Environment Manager. Prompts are never here:
// they are compositor surfaces. Everything shown is what the service reported.
Rectangle {
    id: tray
    required property var controller

    color: LavenderPalette.surface
    implicitWidth: 360
    implicitHeight: 420
    objectName: "trayPopup"

    // The rows, rebuilt whenever the inventory changes.
    property var running: []
    property var stopped: []
    function rebuild() {
        const r = [], s = []
        const m = controller.model
        for (let i = 0; i < m.count; ++i) {
            const id = m.data(m.index(i, 0), 257) // WorkloadIdRole
            const env = m.get(id)
            if (env.workloadState === "running" || env.workloadState === "paused") r.push(env)
            else s.push(env)
        }
        running = r
        stopped = s
    }
    Component.onCompleted: rebuild()
    Connections {
        target: tray.controller.model
        function onDataChanged() { tray.rebuild() }
        function onModelReset() { tray.rebuild() }
        function onRowsInserted() { tray.rebuild() }
        function onRowsRemoved() { tray.rebuild() }
    }

    /// The default way in (6.2.1 Open): a terminal for a container, the display for a VM with graphics, else its console.
    function openDefault(env) {
        if (env.canTerminal) controller.openTerminal(env.workloadId)
        else if (env.canDisplay) controller.openViewer(env.workloadId, "display")
        else if (env.canConsole) controller.openViewer(env.workloadId, "console")
    }
    function canOpen(env) { return env.canTerminal || env.canDisplay || env.canConsole }

    ColumnLayout {
        anchors.fill: parent
        anchors.margins: LavenderPalette.spacing
        spacing: LavenderPalette.spacing

        Label {
            objectName: "trayBanner"
            visible: !tray.controller.connected
            Layout.fillWidth: true
            wrapMode: Text.Wrap
            color: LavenderPalette.caution
            text: tray.controller.error.length === 0 ? "Connecting to the environment service…" : "The environment service is not running. Environments keep running; this list cannot see or control them until it is back."
        }
        Label {
            text: "Environments"
            font.bold: true
            color: LavenderPalette.textPrimary
        }
        Label {
            objectName: "trayNoneRunning"
            visible: tray.controller.connected && tray.running.length === 0
            Layout.fillWidth: true
            wrapMode: Text.Wrap
            color: LavenderPalette.textMuted
            text: "Nothing is running."
        }
        ListView {
            id: runningList
            objectName: "trayRunning"
            Layout.fillWidth: true
            Layout.fillHeight: true
            clip: true
            model: tray.running
            spacing: LavenderPalette.spacing / 2
            delegate: RowLayout {
                id: row
                required property var modelData
                objectName: "trayRow"
                property string workloadId: modelData.workloadId
                width: ListView.view.width
                spacing: LavenderPalette.spacing / 2
                Rectangle {
                    Layout.preferredWidth: 20
                    Layout.preferredHeight: 20
                    radius: 4
                    color: LavenderPalette.lavenderSoft
                    Label { anchors.centerIn: parent; text: row.modelData.name.charAt(0).toUpperCase(); font.bold: true; color: LavenderPalette.textPrimary }
                }
                Label {
                    Layout.fillWidth: true
                    elide: Text.ElideRight
                    textFormat: Text.PlainText
                    color: LavenderPalette.textPrimary
                    text: row.modelData.name + (row.modelData.workloadState === "paused" ? " (paused)" : "")
                }
                Button {
                    objectName: "trayOpen"
                    text: "Open"
                    enabled: tray.canOpen(row.modelData)
                    ToolTip.visible: hovered && !enabled
                    ToolTip.text: "It has no terminal, display or console to open now."
                    onClicked: tray.openDefault(row.modelData)
                }
                Button {
                    objectName: "trayShutDown"
                    text: "Shut Down"
                    enabled: row.modelData.canStop
                    onClicked: tray.controller.perform(row.workloadId, "stop")
                }
                Button {
                    id: moreButton
                    objectName: "trayMore"
                    text: "…"
                    Accessible.name: "More for " + row.modelData.name
                    onClicked: moreMenu.open()
                    Menu {
                        id: moreMenu
                        y: moreButton.height
                        MenuItem { text: "Pause"; enabled: row.modelData.canPause; onTriggered: tray.controller.perform(row.workloadId, "pause") }
                        MenuItem { text: "Resume"; enabled: row.modelData.canResume; onTriggered: tray.controller.perform(row.workloadId, "resume") }
                        MenuItem { text: "Force Stop…"; enabled: row.modelData.canForceStop; onTriggered: tray.controller.openManager(["--environment", row.workloadId]) }
                        MenuSeparator {}
                        MenuItem { objectName: "traySettings"; text: "Settings"; onTriggered: tray.controller.openManager(["--environment", row.workloadId]) }
                    }
                }
            }
        }
        Button {
            id: startButton
            objectName: "trayStart"
            text: "Start…"
            visible: tray.controller.connected
            enabled: tray.stopped.some(e => e.canStart)
            onClicked: startMenu.open()
            Menu {
                id: startMenu
                y: -height
                Repeater {
                    model: tray.stopped
                    MenuItem {
                        required property var modelData
                        objectName: "trayStartItem"
                        text: modelData.name
                        enabled: modelData.canStart
                        onTriggered: tray.controller.perform(modelData.workloadId, "start")
                    }
                }
            }
        }
        Label {
            text: "Devices"
            font.bold: true
            color: LavenderPalette.textPrimary
        }
        Label {
            objectName: "trayDevices"
            Layout.fillWidth: true
            wrapMode: Text.Wrap
            color: LavenderPalette.textMuted
            text: "Devices appear here once the environment service lists them."
        }
        Button {
            objectName: "trayOpenManager"
            Layout.fillWidth: true
            text: "Open Environment Manager"
            onClicked: tray.controller.openManager([])
        }
    }
}
