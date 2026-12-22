import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// One environment: what it is, whether it is running, and what it can reach. Only what the daemon reports is shown here;
// a part that is not reported yet is left out rather than shown empty. Shared by the Environment Manager and Settings.
Rectangle {
    id: page

    required property var manager
    required property string workloadId
    property bool compact: false
    /// The section to open on (`--section` on the command line): overview, network, isolation, activity or apps.
    property string section: ""
    signal closed()

    /// The row as the list holds it, kept current while the page is open.
    property var detail: manager.model.get(workloadId)
    readonly property bool known: !!detail && detail.workloadId !== undefined
    readonly property string stateWord: known ? detail.stateLabel : ""
    readonly property string glyph: !known ? "" : detail.workloadState === "running" ? "●"
                                  : detail.workloadState === "paused" || detail.workloadState === "suspended" ? "◐"
                                  : detail.workloadState === "crashed" ? "✕" : "○"
    readonly property color tone: !known ? LavenderPalette.textMuted : detail.workloadState === "running" ? LavenderPalette.ok
                                : detail.workloadState === "paused" || detail.workloadState === "suspended" ? LavenderPalette.caution
                                : detail.workloadState === "crashed" ? LavenderPalette.danger : LavenderPalette.textMuted

    color: LavenderPalette.surface
    implicitWidth: 560
    implicitHeight: 420

    Connections {
        target: page.manager.model
        function onDataChanged() { page.detail = page.manager.model.get(page.workloadId) }
        function onModelReset() { page.detail = page.manager.model.get(page.workloadId) }
        function onRowsInserted() { page.detail = page.manager.model.get(page.workloadId) }
        function onRowsRemoved() { page.detail = page.manager.model.get(page.workloadId) }
    }
    Component.onCompleted: {
        page.manager.loadIsolation(workloadId)
        const index = { overview: 0, network: 1, isolation: 1, activity: 2, apps: 3, applications: 3 }[section]
        if (index !== undefined) tabs.currentIndex = index
    }

    // The same plain-language reach lines the Network and reach tab shows, kept out of sight for the Overview to quote.
    IsolationView {
        id: sharing
        visible: false
        panel: page.manager.isolation
    }

    ColumnLayout {
        anchors.fill: parent
        anchors.margins: LavenderPalette.spacing
        spacing: LavenderPalette.spacing

        RowLayout {
            Layout.fillWidth: true
            Button { objectName: "detailsBack"; text: "Back to environments"; onClicked: page.closed() }
            Label {
                objectName: "detailsTitle"
                Layout.fillWidth: true
                text: page.known ? page.detail.name : "This environment is no longer in the list"
                color: LavenderPalette.textPrimary
                font.pixelSize: LavenderPalette.fontSizeTitle
                font.bold: true
                elide: Text.ElideRight
            }
        }
        Label {
            objectName: "detailsStatus"
            visible: page.known
            Layout.fillWidth: true
            text: page.glyph + " " + page.stateWord + " · " + (page.known ? page.detail.kindLabel : "") + (page.known && page.detail.group.length > 0 ? " · " + page.detail.group : "")
            color: page.tone
            Accessible.name: page.stateWord
        }

        TabBar {
            id: tabs
            objectName: "detailsTabs"
            visible: page.known
            Layout.fillWidth: true
            TabButton { objectName: "overviewTab"; text: "Overview" }
            TabButton { objectName: "reachTab"; text: "Network and reach" }
            TabButton { objectName: "activityTab"; text: "Activity" }
            TabButton { objectName: "applicationsTab"; text: "Applications" }
        }

        StackLayout {
            visible: page.known
            Layout.fillWidth: true
            Layout.fillHeight: true
            currentIndex: tabs.currentIndex

            // Overview
            ScrollView {
                id: overviewScroll
                clip: true
                contentWidth: availableWidth
                Column {
                    width: overviewScroll.availableWidth
                    spacing: LavenderPalette.spacing
                    Repeater {
                        model: page.known ? [
                            ["Kind", page.detail.kindLabel],
                            ["Status", page.glyph + " " + page.stateWord],
                            ["Group", page.detail.group.length > 0 ? page.detail.group : "None"],
                            ["Provider", page.detail.kind === "LIBVIRT_QEMU_SESSION" ? "Libvirt user session (qemu:///session)" : page.detail.kind === "INTEGRATED_CONTAINER" ? "Rootless Podman, Distrobox-style: integrated with this desktop" : "Rootless Podman"],
                            ["Identifier", page.detail.instanceId]
                        ] : []
                        Label {
                            required property var modelData
                            objectName: "overviewLine"
                            width: parent.width
                            wrapMode: Text.WrapAnywhere
                            textFormat: Text.PlainText
                            color: LavenderPalette.textPrimary
                            text: modelData[0] + ": " + modelData[1]
                        }
                    }
                    // A Distrobox-style container shares parts of this computer. Say which, from the daemon's own report.
                    Label {
                        objectName: "sharingTitle"
                        visible: page.known && page.detail.kind === "INTEGRATED_CONTAINER"
                        width: parent.width
                        wrapMode: Text.Wrap
                        color: LavenderPalette.textPrimary
                        font.bold: true
                        text: "Shares with this computer"
                    }
                    Repeater {
                        model: page.known && page.detail.kind === "INTEGRATED_CONTAINER" ? sharing.reachLines : []
                        Label {
                            required property var modelData
                            objectName: "sharingLine"
                            width: parent.width
                            wrapMode: Text.Wrap
                            textFormat: Text.PlainText
                            color: LavenderPalette.textPrimary
                            text: modelData.kind + ": " + modelData.what
                        }
                    }
                    Label {
                        objectName: "sharingNote"
                        visible: page.known && page.detail.kind === "INTEGRATED_CONTAINER"
                        width: parent.width
                        wrapMode: Text.Wrap
                        color: LavenderPalette.textMuted
                        font.pixelSize: LavenderPalette.fontSizeSmall
                        text: "It runs on this computer's own kernel and is not a boundary like a virtual machine. Network and reach lists everything the daemon reports."
                    }
                    Label {
                        objectName: "feedbackLine"
                        visible: page.known && page.detail.feedback.length > 0
                        width: parent.width
                        wrapMode: Text.Wrap
                        color: LavenderPalette.caution
                        text: page.known ? page.detail.feedback : ""
                    }
                    Flow {
                        width: parent.width
                        spacing: LavenderPalette.spacing / 2
                        Button { objectName: "detailStart"; text: "Start"; visible: page.known && page.detail.canStart; onClicked: page.manager.perform(page.workloadId, "start") }
                        Button { objectName: "detailStop"; text: "Stop"; visible: page.known && page.detail.canStop; onClicked: page.manager.perform(page.workloadId, "stop") }
                        Button { objectName: "detailPause"; text: "Pause"; visible: page.known && page.detail.canPause; onClicked: page.manager.perform(page.workloadId, "pause") }
                        Button { objectName: "detailResume"; text: "Resume"; visible: page.known && page.detail.canResume; onClicked: page.manager.perform(page.workloadId, "resume") }
                        Button { objectName: "detailDisplay"; text: "Display"; visible: page.known && page.detail.canDisplay; onClicked: page.manager.openViewer(page.workloadId, "display") }
                        Button { objectName: "detailConsole"; text: "Console"; visible: page.known && page.detail.canConsole; onClicked: page.manager.openViewer(page.workloadId, "console") }
                        Button { objectName: "detailTerminal"; text: "Terminal"; visible: page.known && page.detail.canTerminal; onClicked: page.manager.openTerminal(page.workloadId) }
                    }
                    Label {
                        width: parent.width
                        wrapMode: Text.Wrap
                        color: LavenderPalette.textMuted
                        font.pixelSize: LavenderPalette.fontSizeSmall
                        text: "Removing and deleting stay in the list, under More, with their confirmations. Hardware, snapshots and activity appear here once the daemon reports them."
                    }
                }
            }

            // Network and reach: exactly what the daemon's isolation panel says.
            ScrollView {
                id: reachScroll
                clip: true
                contentWidth: availableWidth
                IsolationView {
                    width: reachScroll.availableWidth
                    panel: page.manager.isolation
                }
            }

            // Activity: what was asked of this environment from this window, when, and what came of it.
            ColumnLayout {
                id: activityPane
                property var lines: page.manager.activityFor(page.workloadId)
                Connections {
                    target: page.manager
                    function onActivityChanged() { activityPane.lines = page.manager.activityFor(page.workloadId) }
                }
                Label {
                    objectName: "activityEmpty"
                    visible: activityPane.lines.length === 0
                    Layout.fillWidth: true
                    wrapMode: Text.Wrap
                    color: LavenderPalette.textMuted
                    text: "Nothing has been asked of this environment from this window yet. Starts, stops and their results are listed here until the manager closes."
                }
                ListView {
                    objectName: "activityList"
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    clip: true
                    model: activityPane.lines
                    spacing: LavenderPalette.spacing / 2
                    delegate: Label {
                        required property var modelData
                        objectName: "activityLine"
                        width: ListView.view.width
                        wrapMode: Text.Wrap
                        textFormat: Text.PlainText
                        color: modelData.isError ? LavenderPalette.danger : LavenderPalette.textPrimary
                        text: modelData.time + "  " + (modelData.isError ? "Needs attention: " : "") + modelData.text
                    }
                }
            }

            // Applications this container put in the desktop menu (Distrobox's export).
            ColumnLayout {
                id: applicationsPane
                property bool isContainer: page.known && page.detail.kind !== "LIBVIRT_QEMU_SESSION"
                property var apps: isContainer ? page.manager.exportedAppsFor(page.workloadId) : []
                onVisibleChanged: if (visible) apps = isContainer ? page.manager.exportedAppsFor(page.workloadId) : []
                Label {
                    objectName: "applicationsEmpty"
                    visible: applicationsPane.apps.length === 0
                    Layout.fillWidth: true
                    wrapMode: Text.Wrap
                    color: LavenderPalette.textMuted
                    text: applicationsPane.isContainer
                          ? "No applications from this container are in the desktop menu. Inside it, distrobox-export --app NAME adds one."
                          : "A virtual machine has its own desktop; applications are exported from containers."
                }
                ListView {
                    objectName: "applicationsList"
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    clip: true
                    model: applicationsPane.apps
                    spacing: LavenderPalette.spacing / 2
                    delegate: Label {
                        required property var modelData
                        objectName: "applicationLine"
                        width: ListView.view.width
                        wrapMode: Text.Wrap
                        textFormat: Text.PlainText
                        color: LavenderPalette.textPrimary
                        text: modelData.name
                    }
                }
            }
        }
    }
}
