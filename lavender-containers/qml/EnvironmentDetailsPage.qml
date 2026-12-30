import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// One environment: what it is, whether it is running, and what it can reach. Only what the daemon reports is shown here;
// a part that is not reported yet is left out rather than shown empty. Shared by the Environment Manager and Settings.
Rectangle {
    id: page

    required property var manager
    required property string workloadId
    // Embedded in the manager's persistent inspector, with the same real sections.
    property bool compact: false
    property bool initialized: false
    readonly property bool compactSections: compact || width < 600
    readonly property bool conciseOverview: !compact && width < 600
    property bool technicalExpanded: false
    signal expanded()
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

    /// The sections come from the panel registry (tracker #1016 section 5): what the provider can do, in this UI mode, as far as
    /// this window has a view for it. `content` is the view's place in the stack below. A panel without a view yet is listed in
    /// Advanced only, greyed out, with the reason.
    readonly property var views: ({ overview: 0, general: 1, applications: 2, network: 3, isolation: 4, activity: 5, details: 6 })
    readonly property var tabNames: ({ overview: "overviewTab", general: "generalTab", applications: "applicationsTab", network: "networkTab",
                                       isolation: "reachTab", activity: "activityTab", details: "advancedTab" })
    readonly property string uiMode: manager.uiMode
    /// The section asked for opens once the environment is known, since its sections depend on its provider.
    property bool sectionApplied: false
    function applySection() {
        if (sectionApplied || sections.length === 0) return
        sectionApplied = true
        const index = sections.findIndex(s => s.enabled && (s.key === section || (s.aliases || []).indexOf(section) >= 0))
        if (index >= 0) tabs.currentIndex = index
    }
    onSectionsChanged: applySection()
    function showSection(key) {
        const index = sections.findIndex(s => s.enabled && (s.key === key || (s.aliases || []).indexOf(key) >= 0))
        if (index < 0) return false
        tabs.currentIndex = index
        return true
    }
    onWorkloadIdChanged: {
        if (!initialized) return
        technicalExpanded = false
        detail = manager.model.get(workloadId)
        tabs.currentIndex = 0
        sectionApplied = false
        applySection()
        activityPane.lines = manager.activityFor(workloadId)
        manager.loadIsolation(workloadId)
    }
    readonly property var sections: {
        if (!known) return []
        const list = []
        for (const p of manager.panelsFor(detail.kind, uiMode)) {
            const content = views[p.id]
            const works = p.available && content !== undefined
            if (!works && uiMode !== "advanced") continue
            list.push({ key: p.id, title: p.title, tab: tabNames[p.id] || ("panel_" + p.id), content: works ? content : -1, enabled: works,
                        why: works ? "" : (!p.available ? p.providerName + " does not offer this." : unsupported),
                        aliases: p.id === "applications" ? ["apps"] : p.id === "isolation" ? ["reach"] : p.id === "details" ? ["advanced"] : [] })
        }
        return list
    }
    readonly property string isolationGlyph: !known ? "" : detail.isolation === "separate" ? "■" : detail.isolation === "contained" ? "◧"
                                           : detail.isolation === "integrated" ? "⧉" : detail.isolation === "administrator" ? "⚠" : "⬚"
    readonly property string unsupported: "Not available with this version of the environment service."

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
        page.initialized = true
        page.manager.loadIsolation(workloadId)
        applySection()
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
            Button { objectName: "detailsBack"; visible: !page.compact; text: page.conciseOverview ? "Back" : "Back to environments"; icon.name: "go-previous"; Accessible.name: "Back to environments"; onClicked: page.closed() }
            Label {
                objectName: page.compact ? "inspectorTitle" : "detailsTitle"
                Layout.fillWidth: true
                text: page.known ? page.detail.name : "This environment is no longer in the list"
                color: LavenderPalette.textPrimary
                font.pixelSize: page.compact || page.conciseOverview ? LavenderPalette.fontSizeTitle + 5 : LavenderPalette.fontSizeTitle
                font.bold: true
                elide: Text.ElideRight
            }
            ToolButton {
                objectName: "expandInspector"
                visible: page.compact
                text: "Open details"
                icon.name: "go-next"
                onClicked: page.expanded()
            }
        }
        Label {
            objectName: "detailsStatus"
            visible: page.known
            Layout.fillWidth: true
            text: page.conciseOverview && page.known ? page.detail.kindLabel + " · " + page.glyph + " " + page.stateWord + " · " + page.detail.isolationLabel
                  : page.glyph + " " + page.stateWord + " · " + (page.known ? page.isolationGlyph + " " + page.detail.isolationLabel + " · " + page.detail.provider : "") + (page.known && page.detail.group.length > 0 ? " · " + page.detail.group : "")
            color: page.tone
            wrapMode: Text.Wrap
            Accessible.name: page.stateWord
        }

        GridLayout {
            visible: page.known
            Layout.fillWidth: true
            Layout.fillHeight: true
            columns: page.compactSections ? 1 : 2
            rowSpacing: LavenderPalette.spacing
            columnSpacing: LavenderPalette.spacing

        // The section list on the left, as in virt-manager's hardware list and System Settings' sub-categories. A Column, so
        // every section's entry exists at once; Up and Down move between them when it has focus.
        Flow {
            id: tabs
            objectName: "detailsTabs"
            property int currentIndex: 0
            Layout.fillWidth: page.compactSections
            Layout.preferredWidth: page.compactSections ? -1 : (page.width < 520 ? 110 : 150)
            Layout.alignment: Qt.AlignTop
            spacing: page.compactSections ? 2 : 0
            activeFocusOnTab: true
            Accessible.role: Accessible.List
            Accessible.name: "Sections"
            // Up and Down skip what is greyed out.
            function step(by) {
                for (let i = currentIndex + by; i >= 0 && i < page.sections.length; i += by) if (page.sections[i].enabled) { currentIndex = i; return }
            }
            Keys.onUpPressed: step(-1)
            Keys.onDownPressed: step(1)
            Keys.onLeftPressed: step(-1)
            Keys.onRightPressed: step(1)
            Repeater {
                model: page.sections
                ItemDelegate {
                    required property var modelData
                    required property int index
                    objectName: modelData.tab
                    width: page.compactSections ? Math.min(tabs.width, implicitWidth) : tabs.width
                    focusPolicy: Qt.NoFocus
                    highlighted: tabs.currentIndex === index
                    enabled: modelData.enabled
                    text: modelData.title
                    Accessible.name: modelData.title
                    Accessible.description: modelData.why
                    ToolTip.visible: hovered && !enabled
                    ToolTip.text: modelData.why
                    onClicked: tabs.currentIndex = index
                    contentItem: Label {
                        text: parent.text
                        elide: Text.ElideRight
                        color: parent.highlighted ? LavenderPalette.textOnAccent : LavenderPalette.textPrimary
                    }
                    background: Rectangle {
                        color: parent.highlighted ? LavenderPalette.lavender : (parent.hovered ? LavenderPalette.lavenderSoft : "transparent")
                        radius: LavenderPalette.radius / 2
                        border.width: tabs.activeFocus && parent.highlighted ? 1 : 0
                        border.color: LavenderPalette.textPrimary
                    }
                }
            }
        }

        StackLayout {
            Layout.fillWidth: true
            Layout.fillHeight: true
            currentIndex: page.sections[tabs.currentIndex] ? Math.max(0, page.sections[tabs.currentIndex].content) : 0

            // Overview
            ScrollView {
                id: overviewScroll
                clip: true
                contentWidth: availableWidth
                Column {
                    width: overviewScroll.availableWidth
                    spacing: LavenderPalette.spacing
                    Label {
                        visible: page.compact
                        text: "Environment identity"
                        font.bold: true
                        color: LavenderPalette.textPrimary
                        font.pixelSize: LavenderPalette.fontSizeTitle
                    }
                    Repeater {
                        model: page.known && page.compact ? [
                            ["Type", page.detail.kindLabel],
                            ["State", page.stateWord],
                            ["Host", "This computer"],
                            ["Provider", page.detail.provider],
                            ["Isolation", page.detail.isolationLabel],
                            ["Group", page.detail.group.length > 0 ? page.detail.group : "None"],
                            ["Identifier", page.detail.instanceId]
                        ] : []
                        RowLayout {
                            required property var modelData
                            width: parent.width
                            spacing: LavenderPalette.spacing
                            Label {
                                Layout.preferredWidth: 96
                                color: LavenderPalette.textMuted
                                text: modelData[0]
                                Layout.alignment: Qt.AlignTop
                            }
                            Label {
                                objectName: "inspectorFact"
                                Layout.fillWidth: true
                                wrapMode: Text.WrapAnywhere
                                textFormat: Text.PlainText
                                color: LavenderPalette.textPrimary
                                text: modelData[1]
                            }
                        }
                    }
                    Flow {
                        width: parent.width
                        visible: !page.compact
                        spacing: LavenderPalette.spacing / 2
                        Button { objectName: "detailStart"; text: "Start"; icon.name: "media-playback-start"; highlighted: page.conciseOverview; font.bold: page.conciseOverview; visible: page.known && page.detail.canStart; onClicked: page.manager.perform(page.workloadId, "start") }
                        Button { objectName: "detailResume"; text: "Resume"; icon.name: "media-playback-start"; highlighted: page.conciseOverview; font.bold: page.conciseOverview; visible: page.known && page.detail.canResume; onClicked: page.manager.perform(page.workloadId, "resume") }
                        Button { objectName: "detailDisplay"; text: "Display"; icon.name: "video-display"; highlighted: page.conciseOverview; font.bold: page.conciseOverview; visible: page.known && page.detail.canDisplay; onClicked: page.manager.openViewer(page.workloadId, "display") }
                        Button { objectName: "detailTerminal"; text: "Terminal"; icon.name: "utilities-terminal"; highlighted: page.conciseOverview; font.bold: page.conciseOverview; visible: page.known && page.detail.canTerminal; onClicked: page.manager.openTerminal(page.workloadId) }
                        Button { objectName: "detailConsole"; text: "Console"; icon.name: "utilities-terminal"; visible: page.known && page.detail.canConsole; onClicked: page.manager.openViewer(page.workloadId, "console") }
                        Button { objectName: "detailStop"; text: "Stop"; icon.name: "system-shutdown"; visible: page.known && page.detail.canStop; onClicked: page.manager.perform(page.workloadId, "stop") }
                        Button { objectName: "detailPause"; text: "Pause"; icon.name: "media-playback-pause"; visible: page.known && page.detail.canPause; onClicked: page.manager.perform(page.workloadId, "pause") }
                    }
                    Button {
                        objectName: "technicalDetailsToggle"
                        visible: page.conciseOverview
                        text: page.technicalExpanded ? "Hide technical details" : "Technical details"
                        icon.name: page.technicalExpanded ? "go-up" : "go-down"
                        onClicked: page.technicalExpanded = !page.technicalExpanded
                    }
                    Repeater {
                        model: page.known && !page.compact ? [
                            ["Kind", page.detail.kindLabel],
                            ["Status", page.glyph + " " + page.stateWord],
                            ["Group", page.detail.group.length > 0 ? page.detail.group : "None"],
                            ["Host", "This computer"],
                            ["Provider", page.detail.kind === "LIBVIRT_QEMU_SESSION" ? "Libvirt user session (qemu:///session)" : page.detail.kind === "INTEGRATED_CONTAINER" ? "Rootless Podman, Distrobox-style: integrated with this desktop" : "Rootless Podman"],
                            ["Identifier", page.detail.instanceId]
                        ] : []
                        Label {
                            required property var modelData
                            objectName: "overviewLine"
                            visible: !page.conciseOverview || page.technicalExpanded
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
                        visible: page.known && page.detail.kind === "INTEGRATED_CONTAINER" && (!page.conciseOverview || page.technicalExpanded)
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
                            visible: !page.conciseOverview || page.technicalExpanded
                            width: parent.width
                            wrapMode: Text.Wrap
                            textFormat: Text.PlainText
                            color: LavenderPalette.textPrimary
                            text: modelData.kind + ": " + modelData.what
                        }
                    }
                    Label {
                        objectName: "sharingNote"
                        visible: page.known && page.detail.kind === "INTEGRATED_CONTAINER" && (!page.conciseOverview || page.technicalExpanded)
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
                    Label {
                        width: parent.width
                        wrapMode: Text.Wrap
                        color: LavenderPalette.textMuted
                        font.pixelSize: LavenderPalette.fontSizeSmall
                        visible: !page.conciseOverview || page.technicalExpanded
                        text: page.compact ? "Hardware and snapshot details are not reported by this version of the service." : "Removing and deleting stay in the list, under More, with their confirmations. Hardware, snapshots and activity appear here once the daemon reports them."
                    }
                }
            }

            // General (6.3.2): what the service reports, read only until it can take changes.
            ScrollView {
                id: generalScroll
                clip: true
                contentWidth: availableWidth
                ColumnLayout {
                    width: generalScroll.availableWidth
                    spacing: LavenderPalette.spacing
                    Repeater {
                        model: page.known ? [
                            ["Name", page.detail.name],
                            ["Label", "No label set"],
                            ["Kind", page.detail.environmentKindLabel],
                            ["Provider", page.detail.provider],
                            ["Template", "Not reported by this version of the environment service"]
                        ] : []
                        Label {
                            required property var modelData
                            objectName: "generalLine"
                            Layout.fillWidth: true
                            wrapMode: Text.Wrap
                            textFormat: Text.PlainText
                            color: LavenderPalette.textPrimary
                            text: modelData[0] + ": " + modelData[1]
                        }
                    }
                    LavenderCheckBox { text: page.known && page.detail.kind === "LIBVIRT_QEMU_SESSION" ? "Start when you sign in" : "Start when you sign in"; enabled: false; ToolTip.visible: hovered; ToolTip.text: page.unsupported }
                    LavenderCheckBox { text: "Include in backups"; enabled: false; ToolTip.visible: hovered; ToolTip.text: page.unsupported }
                    Label {
                        objectName: "generalNotice"
                        Layout.fillWidth: true
                        wrapMode: Text.Wrap
                        color: LavenderPalette.textMuted
                        text: "Renaming, labels, tags and start-up choices are not available with this version of the environment service. Unenrol and Delete are in the list's More menu, with their confirmations."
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

            // Network (6.3.6): the source and firewall rules need the service's network operations; until then, what it reports.
            ScrollView {
                id: networkScroll
                clip: true
                contentWidth: availableWidth
                ColumnLayout {
                    width: networkScroll.availableWidth
                    spacing: LavenderPalette.spacing
                    Label {
                        objectName: "networkNotice"
                        Layout.fillWidth: true
                        wrapMode: Text.Wrap
                        color: LavenderPalette.textMuted
                        text: "Choosing the network source and firewall rules is " + page.unsupported.charAt(0).toLowerCase() + page.unsupported.slice(1) + " What this environment can reach is under Isolation."
                    }
                    Button { text: "Show Isolation"; onClicked: tabs.currentIndex = Math.max(0, page.sections.findIndex(s => s.key === "isolation")) }
                }
            }

            // Isolation (6.3.9): exactly what the daemon's isolation panel says.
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

            // Advanced (6.3.12): provider-specific, read only.
            ScrollView {
                id: advancedScroll
                clip: true
                contentWidth: availableWidth
                ColumnLayout {
                    width: advancedScroll.availableWidth
                    spacing: LavenderPalette.spacing
                    Repeater {
                        model: page.known ? [
                            ["Inventory id", page.workloadId],
                            ["Provider kind", page.detail.kind],
                            ["Instance", page.detail.instanceId]
                        ] : []
                        Label {
                            required property var modelData
                            objectName: "advancedLine"
                            Layout.fillWidth: true
                            wrapMode: Text.WrapAnywhere
                            textFormat: Text.PlainText
                            font.family: "monospace"
                            color: LavenderPalette.textPrimary
                            text: modelData[0] + ": " + modelData[1]
                        }
                    }
                    Label {
                        objectName: "advancedNotice"
                        Layout.fillWidth: true
                        wrapMode: Text.Wrap
                        color: LavenderPalette.textMuted
                        text: (page.known && page.detail.kind === "LIBVIRT_QEMU_SESSION" ? "The domain XML is" : "The container's create arguments are") + " not available with this version of the environment service."
                    }
                }
            }
        }
        }
    }
}
