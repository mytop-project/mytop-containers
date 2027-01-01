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
    /// Whether the page draws its own title, status and Back or Open details row. The manager's workspace turns it off when its
    /// own header, above the page, already names the environment and holds its actions.
    property bool showHeader: true
    property bool initialized: false
    readonly property bool compactSections: compact || width < 600
    readonly property bool conciseOverview: !compact
    property bool technicalExpanded: false
    signal expanded()
    /// The section to open on (`--section` on the command line): overview, network, isolation, activity or apps.
    property string section: ""
    signal closed()

    /// The row as the list holds it, kept current while the page is open.
    property var detail: manager.model.get(workloadId)
    readonly property bool known: !!detail && detail.workloadId !== undefined
    readonly property string boxInstance: known && detail.kind === "INTEGRATED_CONTAINER" ? detail.instanceId : ""
    property bool nativeBox: false
    property string pendingBoxAction: ""
    property string boxMessage: ""
    function boxAction(operation, file) {
        if (!boxInstance || pendingBoxAction) return
        pendingBoxAction = operation
        boxMessage = operation === "check" ? "" : "Waiting for Distrobox…"
        manager.boxAction(workloadId, boxInstance, operation, file || "")
    }
    function checkBox() {
        nativeBox = false
        pendingBoxAction = ""
        boxMessage = ""
        desktopFile.clear()
        removeLauncher.close()
        if (boxInstance) boxAction("check")
    }
    onBoxInstanceChanged: if (initialized) checkBox()
    Connections {
        target: page.manager
        function onBoxResult(id, instance, operation, error, apps) {
            if (id !== page.workloadId || instance !== page.boxInstance || operation !== page.pendingBoxAction) return
            page.pendingBoxAction = ""
            if (operation === "check") {
                page.nativeBox = !error
                page.boxMessage = error ? "Native Distrobox actions unavailable. " + error : ""
            } else if (error) page.boxMessage = error
            else if (operation === "list-apps") {
                applicationsPane.apps = apps
                page.boxMessage = apps.length ? "Exported applications: " + apps.length : "No exported applications."
            } else if (operation === "upgrade") page.boxMessage = page.manager.lastResult
            else {
                applicationsPane.apps = page.manager.exportedAppsFor(page.workloadId)
                page.boxMessage = operation === "export-app" ? "Distrobox finished exporting the launcher." : "Distrobox finished removing the launcher."
            }
        }
    }
    readonly property string stateWord: known ? detail.stateLabel : ""
    readonly property bool resourceSupported: known && detail.kind === "ROOTLESS_PODMAN" && (detail.workloadState === "running" || detail.workloadState === "paused")
    readonly property var observation: manager.resourceObservation.id === workloadId && known && manager.resourceObservation.instance === detail.instanceId ? manager.resourceObservation : ({})
    readonly property var resourceReport: observation.report || ({})
    // Both libvirt kinds are VMs; they stay two kinds, with their own provider words below.
    readonly property bool vmSupported: known && (detail.kind === "LIBVIRT_QEMU_SESSION" || detail.kind === "LIBVIRT_QEMU_SYSTEM")
    readonly property var configuration: manager.vmConfiguration.id === workloadId && known && manager.vmConfiguration.instance === detail.instanceId ? manager.vmConfiguration : ({})
    readonly property var vmReport: configuration.report || ({})
    function reported(value) { return value !== undefined && value !== null }
    function memoryText(bytes) {
        if (!reported(bytes)) return ""
        return bytes >= 1073741824 ? (bytes / 1073741824).toLocaleString(Qt.locale(), "f", bytes % 1073741824 === 0 ? 0 : 1) + " GiB" : (bytes / 1048576).toFixed(0) + " MiB"
    }
    function loadVmConfig() { if (vmSupported) manager.loadVmConfiguration(workloadId) }
    readonly property bool vmConfigured: vmSupported && !!configuration.report
    readonly property var vmResourceItems: [
        { label: "Virtual CPUs", value: vmReport.vcpus, maximum: vmReport.maxVcpus, display: reported(vmReport.vcpus) ? String(vmReport.vcpus) : "", maxDisplay: reported(vmReport.maxVcpus) ? String(vmReport.maxVcpus) : "" },
        { label: "Memory", value: vmReport.memoryBytes, maximum: vmReport.maxMemoryBytes, display: memoryText(vmReport.memoryBytes), maxDisplay: memoryText(vmReport.maxMemoryBytes) }
    ].filter(item => reported(item.value) || reported(item.maximum))
    function observed(reading) { return !!reading && reading.state === "OBSERVED" && reading.value !== undefined && reading.value !== null }
    function loadResources() { if (resourceSupported) manager.loadResourceObservation(workloadId) }
    readonly property string glyph: !known ? "" : detail.workloadState === "running" ? "●"
                                  : detail.workloadState === "paused" || detail.workloadState === "suspended" ? "◐"
                                  : detail.workloadState === "crashed" ? "✕" : "○"
    readonly property color tone: !known ? LavenderPalette.textMuted : detail.workloadState === "running" ? LavenderPalette.ok
                                : detail.workloadState === "paused" || detail.workloadState === "suspended" ? LavenderPalette.caution
                                : detail.workloadState === "crashed" ? LavenderPalette.danger : LavenderPalette.textMuted

    /// The sections come from the panel registry (tracker #1016 section 5): what the provider can do, in this UI mode, as far as
    /// this window has a view for it. `content` is the view's place in the stack below. A panel without a view yet is listed in
    /// Advanced only, greyed out, with the reason.
    readonly property var views: ({ overview: 0, general: 1, applications: 2, network: 3, isolation: 4, activity: 5, details: 6, resources: 7, storage: 8 })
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
    onResourceSupportedChanged: if (initialized && resourceSupported) loadResources()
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
        loadResources()
        loadVmConfig()
        manager.loadEnvironment(workloadId)
    }
    // The daemon's environment object and what this program may change (tracker #1037, J5).
    readonly property var environment: manager.environment.id === workloadId ? manager.environment : ({})
    readonly property var environmentCaps: manager.environmentCapabilities.id === workloadId ? manager.environmentCapabilities : ({})
    readonly property var labelWords: ["", "red", "orange", "yellow", "green", "grey", "blue", "purple", "black"]
    function settingAvailable(field) {
        const s = environmentCaps.settings ? environmentCaps.settings[field] : undefined
        return s !== undefined && s.status === "available"
    }
    function settingReason(field) {
        const s = environmentCaps.settings ? environmentCaps.settings[field] : undefined
        return s !== undefined && s.status !== "available" ? (s.reason || "") : ""
    }
    function capitalised(word) { return word ? word.charAt(0).toUpperCase() + word.slice(1) : "None" }
    readonly property var sections: {
        if (!known) return []
        const list = []
        for (const p of manager.panelsFor(detail.kind, uiMode)) {
            const content = views[p.id]
            const works = p.available && content !== undefined && ((p.id !== "resources" && p.id !== "storage") || page.vmSupported)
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
        checkBox()
        page.manager.loadIsolation(workloadId)
        loadResources()
        loadVmConfig()
        page.manager.loadEnvironment(workloadId)
        applySection()
    }

    // The same plain-language reach lines the Network and reach tab shows, kept out of sight for the Overview to quote.
    IsolationView {
        id: sharing
        visible: false
        panel: page.manager.isolation
    }

    /// A compact, theme-aware section in the Overview. Contents stay in their natural reading order.
    component OverviewGroup: Frame {
        id: group
        property string title
        default property alias groupContent: groupBody.data
        Layout.fillWidth: true
        Layout.alignment: Qt.AlignTop
        padding: LavenderPalette.spacingLarge
        Accessible.role: Accessible.Grouping
        Accessible.name: title
        background: Rectangle {
            radius: LavenderPalette.radius
            color: LavenderPalette.surfaceRaised
            border.width: 1
            border.color: Qt.tint(LavenderPalette.surface, Qt.rgba(LavenderPalette.textMuted.r, LavenderPalette.textMuted.g, LavenderPalette.textMuted.b, 0.22))
        }
        contentItem: ColumnLayout {
            id: groupBody
            spacing: LavenderPalette.spacing
            Label {
                text: group.title
                color: LavenderPalette.textPrimary
                font.pixelSize: LavenderPalette.fontSizeTitle
                font.bold: true
                Accessible.role: Accessible.Heading
            }
            Rectangle {
                Layout.fillWidth: true
                Layout.preferredHeight: 1
                color: LavenderPalette.textMuted
                opacity: 0.22
                Accessible.ignored: true
            }
        }
    }
    component VmResources: Column {
        spacing: LavenderPalette.spacing
        Repeater {
            model: page.vmResourceItems
            RowLayout {
                required property var modelData
                width: parent.width
                height: implicitHeight
                Label { Layout.preferredWidth: 110; text: modelData.label; color: LavenderPalette.textMuted }
                Label { objectName: modelData.label === "Virtual CPUs" ? "vmCpuValue" : "vmMemoryValue"; Layout.fillWidth: true; text: modelData.display; color: LavenderPalette.textPrimary; font.bold: true; font.pixelSize: LavenderPalette.fontSizeTitle; visible: modelData.display.length > 0 }
                Label { visible: modelData.maxDisplay.length > 0 && modelData.maxDisplay !== modelData.display; text: "Max " + modelData.maxDisplay; color: LavenderPalette.textMuted }
            }
        }
    }
    component VmDisks: ColumnLayout {
        spacing: LavenderPalette.spacing / 2
        Label { visible: page.reported(page.vmReport.disks) && page.vmReport.disks.length === 0; text: "No configured storage devices"; color: LavenderPalette.textMuted }
        Repeater {
            model: page.vmReport.disks || []
            Rectangle {
                required property var modelData
                required property int index
                objectName: "vmDiskRow"
                Layout.fillWidth: true
                implicitHeight: diskRow.implicitHeight + 2 * LavenderPalette.spacing
                color: index % 2 === 0 ? LavenderPalette.surfaceRaised : LavenderPalette.surface
                RowLayout {
                    id: diskRow
                    anchors.fill: parent
                    anchors.margins: LavenderPalette.spacing
                    spacing: LavenderPalette.spacing
                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 1
                        Label { Layout.fillWidth: true; textFormat: Text.PlainText; text: modelData.target || modelData.device || "Storage device"; color: LavenderPalette.textPrimary; font.bold: true; elide: Text.ElideRight }
                        Label { Layout.fillWidth: true; textFormat: Text.PlainText; wrapMode: Text.WordWrap; text: [modelData.device, modelData.bus, modelData.format].filter(v => !!v).join(" · "); visible: text.length > 0; color: LavenderPalette.textMuted }
                    }
                    Label { visible: page.reported(modelData.readOnly); text: modelData.readOnly ? "Read only" : "Writable"; color: LavenderPalette.textMuted }
                }
                Accessible.name: [modelData.target, modelData.device, modelData.bus, modelData.format, page.reported(modelData.readOnly) ? (modelData.readOnly ? "Read only" : "Writable") : ""].filter(v => !!v).join(", ")
            }
        }
    }
    component VmInterfaces: ColumnLayout {
        spacing: LavenderPalette.spacing / 2
        Label { visible: page.reported(page.vmReport.interfaces) && page.vmReport.interfaces.length === 0; text: "No configured network interfaces"; color: LavenderPalette.textMuted }
        Repeater {
            model: page.vmReport.interfaces || []
            Rectangle {
                required property var modelData
                required property int index
                objectName: "vmInterfaceRow"
                Layout.fillWidth: true
                implicitHeight: interfaceRow.implicitHeight + 2 * LavenderPalette.spacing
                color: index % 2 === 0 ? LavenderPalette.surfaceRaised : LavenderPalette.surface
                RowLayout {
                    id: interfaceRow
                    anchors.fill: parent
                    anchors.margins: LavenderPalette.spacing
                    Label { Layout.fillWidth: true; textFormat: Text.PlainText; text: modelData.type || "Network interface"; color: LavenderPalette.textPrimary; font.bold: true; elide: Text.ElideRight }
                    Label { visible: !!modelData.model; textFormat: Text.PlainText; text: modelData.model || ""; color: LavenderPalette.textMuted }
                }
                Accessible.name: [modelData.type, modelData.model].filter(v => !!v).join(", ")
            }
        }
    }
    component VmConfigStatus: RowLayout {
        Layout.fillWidth: true
        Label { Layout.fillWidth: true; wrapMode: Text.WordWrap; text: page.configuration.pending ? "Reading configured hardware…" : "Configuration could not be read"; color: LavenderPalette.textMuted }
        Button { objectName: "retryVmConfiguration"; text: "Retry"; visible: !page.configuration.pending; onClicked: page.loadVmConfig() }
    }

    ColumnLayout {
        anchors.fill: parent
        anchors.margins: LavenderPalette.spacing
        spacing: LavenderPalette.spacing

        RowLayout {
            Layout.fillWidth: true
            visible: page.showHeader
            Button { objectName: page.showHeader ? "detailsBack" : ""; visible: !page.compact; text: page.conciseOverview ? "Back" : "Back to environments"; icon.name: "go-previous"; Accessible.name: "Back to environments"; onClicked: page.closed() }
            Label {
                objectName: !page.showHeader ? "" : page.compact ? "inspectorTitle" : "detailsTitle"
                Layout.fillWidth: true
                text: page.known ? page.detail.name : "This environment is no longer in the list"
                color: LavenderPalette.textPrimary
                font.pixelSize: page.compact || page.conciseOverview ? LavenderPalette.fontSizeTitle + 5 : LavenderPalette.fontSizeTitle
                font.bold: true
                elide: Text.ElideRight
            }
            ToolButton {
                objectName: page.showHeader ? "expandInspector" : ""
                visible: page.compact
                text: "Open details"
                icon.name: "go-next"
                onClicked: page.expanded()
            }
        }
        Label {
            objectName: page.showHeader ? "detailsStatus" : ""
            visible: page.known && page.showHeader
            Layout.fillWidth: true
            text: page.conciseOverview && page.known ? page.detail.kindLabel + " · " + page.glyph + " " + page.stateWord + " · " + page.detail.isolationLabel
                  : page.glyph + " " + page.stateWord + " · " + (page.known ? page.isolationGlyph + " " + page.detail.isolationLabel + " · " + page.detail.provider : "") + (page.known && page.detail.group.length > 0 ? " · " + page.detail.group : "")
            color: page.tone
            wrapMode: Text.Wrap
            Accessible.name: page.stateWord
        }

        Flow {
                        objectName: "detailActions"
                        Layout.fillWidth: true
                        visible: !page.compact && page.known
                        spacing: LavenderPalette.spacing / 2
                        Button { objectName: "detailStart"; text: "Start"; icon.name: "media-playback-start"; highlighted: page.conciseOverview; font.bold: page.conciseOverview; visible: page.known && page.detail.canStart; onClicked: page.manager.perform(page.workloadId, "start") }
                        Button { objectName: "detailResume"; text: "Resume"; icon.name: "media-playback-start"; highlighted: page.conciseOverview; font.bold: page.conciseOverview; visible: page.known && page.detail.canResume; onClicked: page.manager.perform(page.workloadId, "resume") }
                        Button { objectName: "detailDisplay"; text: "Open display"; icon.name: "video-display"; highlighted: page.conciseOverview; font.bold: page.conciseOverview; visible: page.known && page.detail.canDisplay; onClicked: page.manager.openViewer(page.workloadId, "display") }
                        Button { objectName: "detailTerminal"; text: "Terminal"; icon.name: "utilities-terminal"; highlighted: page.conciseOverview; font.bold: page.conciseOverview; visible: page.known && (page.detail.canTerminal || (page.nativeBox && page.detail.canStart)); onClicked: page.manager.openTerminal(page.workloadId) }
                        Button { objectName: "boxUpgrade"; text: "Upgrade in terminal"; visible: page.nativeBox; enabled: !page.pendingBoxAction; onClicked: page.boxAction("upgrade") }
                        Button { objectName: "detailConsole"; text: "Open console"; icon.name: "utilities-terminal"; visible: page.known && page.detail.canConsole; onClicked: page.manager.openViewer(page.workloadId, "console") }
                        Button { objectName: "detailStop"; text: "Stop"; icon.name: "system-shutdown"; visible: page.known && page.detail.canStop; onClicked: page.manager.perform(page.workloadId, "stop") }
                        Button { objectName: "detailPause"; text: "Pause"; icon.name: "media-playback-pause"; visible: page.known && page.detail.canPause; onClicked: page.manager.perform(page.workloadId, "pause") }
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
                    GridLayout {
                        objectName: "overviewCards"
                        visible: page.known
                        width: Math.min(parent.width, 1120)
                        columns: width >= 680 ? 2 : 1
                        rowSpacing: LavenderPalette.spacing
                        columnSpacing: LavenderPalette.spacing
                        // Identity: what it is, and what runs it.
                        OverviewGroup {
                            objectName: "identityGroup"
                            title: "Identity"
                            Layout.preferredWidth: 1
                            Repeater {
                                model: page.known ? [
                                    ["Type", page.detail.kindLabel],
                                    ["Label", page.environment.label ? page.capitalised(page.environment.label) : ""],
                                    ["Provider", page.detail.provider],
                                    ["Group", page.detail.group],
                                    ["Host", "This computer"]
                                ].filter(f => f[1] && f[1].length > 0) : []
                                RowLayout {
                                    required property var modelData
                                    Layout.fillWidth: true
                                    spacing: LavenderPalette.spacing
                                    Label { Layout.preferredWidth: 72; text: modelData[0]; color: LavenderPalette.textMuted; font.pixelSize: LavenderPalette.fontSizeSmall }
                                    Label { objectName: "identityValue"; Layout.fillWidth: true; text: modelData[1]; textFormat: Text.PlainText; wrapMode: Text.WordWrap; color: LavenderPalette.textPrimary }
                                    Accessible.name: modelData[0] + ": " + modelData[1]
                                }
                            }
                        }
                        // Isolation: how far it is from this computer, with the claims the service observed.
                        OverviewGroup {
                            objectName: "isolationGroup"
                            title: "Isolation"
                            Layout.preferredWidth: 1
                            Label {
                                objectName: "isolationSummary"
                                Layout.fillWidth: true
                                text: page.known ? page.isolationGlyph + " " + page.detail.isolationLabel : ""
                                color: LavenderPalette.textPrimary
                                font.bold: true
                                wrapMode: Text.WordWrap
                            }
                            Repeater {
                                model: sharing.available && sharing.panel.compartmentId === page.workloadId ? (sharing.panel.claims || []).filter(c => c.verdict === "PROVEN") : []
                                Label {
                                    required property var modelData
                                    Layout.fillWidth: true
                                    wrapMode: Text.WordWrap
                                    text: "✓ " + sharing.words(modelData.guarantee)
                                    color: LavenderPalette.ok
                                    Accessible.name: sharing.words(modelData.guarantee) + ", observed"
                                }
                            }
                            Repeater {
                                model: sharing.available && sharing.panel.compartmentId === page.workloadId ? (sharing.panel.residual || []).filter(r => !r.planned).slice(0, 2) : []
                                Label { required property var modelData; Layout.fillWidth: true; wrapMode: Text.WordWrap; textFormat: Text.PlainText; text: modelData.text; color: LavenderPalette.textMuted }
                            }
                        }
                        // Resources: what a VM is configured with, and what a running container is observed using.
                        OverviewGroup {
                            objectName: "resourcesGroup"
                            title: "Resources"
                            Layout.columnSpan: parent.columns
                            Layout.preferredWidth: 1
                            ColumnLayout {
                                objectName: "vmConfigurationOverview"
                                visible: page.vmSupported
                                Layout.fillWidth: true
                                spacing: LavenderPalette.spacing
                                RowLayout {
                                    visible: page.vmConfigured
                                    Layout.fillWidth: true
                                    Label { Layout.fillWidth: true; text: "Configured · read only"; color: LavenderPalette.textMuted; font.pixelSize: LavenderPalette.fontSizeSmall }
                                    ToolButton { objectName: "refreshVmConfiguration"; icon.name: "view-refresh"; text: "Refresh configuration"; display: AbstractButton.IconOnly; onClicked: page.loadVmConfig() }
                                }
                                VmConfigStatus { visible: !page.vmConfigured }
                                VmResources { visible: page.vmConfigured && page.vmResourceItems.length > 0; Layout.fillWidth: true }
                                GridLayout {
                                    visible: page.vmConfigured && (page.reported(page.vmReport.disks) || page.reported(page.vmReport.interfaces))
                                    Layout.fillWidth: true
                                    columns: width >= 680 ? 2 : 1
                                    rowSpacing: LavenderPalette.spacing
                                    columnSpacing: LavenderPalette.spacingLarge
                                    ColumnLayout {
                                        visible: page.reported(page.vmReport.disks)
                                        Layout.fillWidth: true
                                        Layout.preferredWidth: 1
                                        Layout.alignment: Qt.AlignTop
                                        Label { text: "Storage"; font.bold: true; color: LavenderPalette.textPrimary }
                                        VmDisks { Layout.fillWidth: true }
                                    }
                                    ColumnLayout {
                                        visible: page.reported(page.vmReport.interfaces)
                                        Layout.fillWidth: true
                                        Layout.preferredWidth: 1
                                        Layout.alignment: Qt.AlignTop
                                        Label { text: "Network"; font.bold: true; color: LavenderPalette.textPrimary }
                                        VmInterfaces { Layout.fillWidth: true }
                                    }
                                }
                            }
                            Label {
                                objectName: "resourcesNotReading"
                                visible: !page.vmSupported && !page.resourceSupported
                                Layout.fillWidth: true
                                wrapMode: Text.WordWrap
                                color: LavenderPalette.textMuted
                                text: "Readings appear while it is running."
                            }
                            ColumnLayout {
                                objectName: "resourceReadings"
                                visible: page.resourceSupported
                                Layout.fillWidth: true
                                Label { objectName: "observedMemory"; visible: page.observed(page.resourceReport.memoryCurrentBytes); Layout.fillWidth: true; text: page.observed(page.resourceReport.memoryCurrentBytes) ? (page.resourceReport.memoryCurrentBytes.value / 1048576).toFixed(0) + " MiB RAM in use" : ""; color: LavenderPalette.textPrimary; font.bold: true; font.pixelSize: LavenderPalette.fontSizeTitle }
                                Label { objectName: "observedCpuTime"; visible: page.observed(page.resourceReport.cpu); Layout.fillWidth: true; text: page.observed(page.resourceReport.cpu) ? (page.resourceReport.cpu.value.usageUsec / 1000000).toFixed(1) + " s total CPU time" : ""; color: LavenderPalette.textPrimary }
                                Label { visible: page.observed(page.resourceReport.ioPressure) && !!page.resourceReport.ioPressure.value.some; Layout.fillWidth: true; text: page.observed(page.resourceReport.ioPressure) && !!page.resourceReport.ioPressure.value.some ? page.resourceReport.ioPressure.value.some.avg10.toFixed(1) + "% I/O pressure (10 s)" : ""; color: LavenderPalette.textMuted }
                                Label { visible: !!page.observation.pending || !!page.observation.unavailable; Layout.fillWidth: true; wrapMode: Text.WordWrap; text: page.observation.pending ? "Reading resources…" : "Readings unavailable"; color: LavenderPalette.textMuted }
                                Button { objectName: "refreshResources"; text: "Refresh"; enabled: !page.observation.pending; onClicked: page.loadResources() }
                            }
                        }
                        // Recent activity: only when this window has asked something of it.
                        OverviewGroup {
                            objectName: "recentActivityGroup"
                            title: "Recent activity"
                            visible: activityPane.lines.length > 0
                            Layout.columnSpan: parent.columns
                            Layout.preferredWidth: 1
                            Repeater {
                                model: activityPane.lines.slice(0, 3)
                                Label { required property var modelData; Layout.fillWidth: true; wrapMode: Text.WordWrap; textFormat: Text.PlainText; text: modelData.text; color: modelData.isError ? LavenderPalette.danger : LavenderPalette.textPrimary }
                            }
                        }
                    }
                    Button {
                        objectName: "technicalDetailsToggle"
                        visible: page.known
                        text: page.technicalExpanded ? "Hide technical details" : "Technical details"
                        icon.name: page.technicalExpanded ? "go-up" : "go-down"
                        onClicked: page.technicalExpanded = !page.technicalExpanded
                    }
                    Repeater {
                        model: page.known ? [
                            ["Kind", page.detail.kindLabel],
                            ["Status", page.glyph + " " + page.stateWord],
                            ["Group", page.detail.group.length > 0 ? page.detail.group : "None"],
                            ["Host", "This computer"],
                            ["Provider", page.detail.kind === "LIBVIRT_QEMU_SESSION" ? "Libvirt user session (qemu:///session)" : page.detail.kind === "LIBVIRT_QEMU_SYSTEM" ? "Libvirt system connection (qemu:///system), opened with your own libvirt authorization" : page.detail.kind === "INTEGRATED_CONTAINER" ? "Rootless Podman, Distrobox-style: integrated with this desktop" : "Rootless Podman"],
                            ["Identifier", page.detail.instanceId]
                        ] : []
                        Label {
                            required property var modelData
                            objectName: "overviewLine"
                            visible: page.technicalExpanded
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
                        visible: page.known && page.detail.kind === "INTEGRATED_CONTAINER" && page.technicalExpanded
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
                            visible: page.technicalExpanded
                            width: parent.width
                            wrapMode: Text.Wrap
                            textFormat: Text.PlainText
                            color: LavenderPalette.textPrimary
                            text: modelData.kind + ": " + modelData.what
                        }
                    }
                    Label {
                        objectName: "sharingNote"
                        visible: page.known && page.detail.kind === "INTEGRATED_CONTAINER" && page.technicalExpanded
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
                            ["Kind", page.detail.environmentKindLabel],
                            ["Provider", page.detail.provider]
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
                    // The fields the person sets on the environment. Each control is enabled only when the service says
                    // this program may change it, and says why not otherwise.
                    GridLayout {
                        id: personFields
                        objectName: "environmentFields"
                        visible: page.known && page.environment.pending === false && page.environment.unavailable === undefined
                        Layout.fillWidth: true
                        Layout.maximumWidth: 720
                        columns: 2
                        columnSpacing: LavenderPalette.spacing
                        rowSpacing: LavenderPalette.spacing
                        Label { text: "Label"; color: LavenderPalette.textMuted }
                        ComboBox {
                            id: labelChoice
                            objectName: "environmentLabel"
                            Layout.fillWidth: true
                            model: page.labelWords.map(w => page.capitalised(w))
                            currentIndex: Math.max(0, page.labelWords.indexOf(page.environment.label || ""))
                            enabled: page.settingAvailable("label")
                            Accessible.name: "Label colour"
                        }
                        Label { text: "Tags"; color: LavenderPalette.textMuted }
                        TextField {
                            id: tagsField
                            objectName: "environmentTags"
                            Layout.fillWidth: true
                            text: (page.environment.tags || []).join(", ")
                            placeholderText: "work, web"
                            enabled: page.settingAvailable("tags")
                            Accessible.name: "Tags, separated by commas"
                        }
                        Label { text: "Description"; color: LavenderPalette.textMuted }
                        TextField {
                            id: descriptionField
                            objectName: "environmentDescription"
                            Layout.fillWidth: true
                            text: page.environment.description || ""
                            maximumLength: 512
                            enabled: page.settingAvailable("description")
                        }
                        Label { text: "Notes"; color: LavenderPalette.textMuted; Layout.alignment: Qt.AlignTop }
                        TextArea {
                            id: notesField
                            objectName: "environmentNotes"
                            Layout.fillWidth: true
                            Layout.preferredHeight: 96
                            wrapMode: TextEdit.Wrap
                            text: page.environment.notes || ""
                            enabled: page.settingAvailable("notes")
                            Accessible.name: "Notes, never shown inside the environment"
                        }
                        Item { Layout.preferredWidth: 1 }
                        RowLayout {
                            Button {
                                objectName: "environmentSave"
                                text: "Save changes"
                                enabled: page.settingAvailable("label") || page.settingAvailable("tags") || page.settingAvailable("notes")
                                onClicked: {
                                    const changes = []
                                    const word = page.labelWords[labelChoice.currentIndex]
                                    if (word !== (page.environment.label || "")) changes.push(["label", word])
                                    const tags = tagsField.text.split(",").map(t => t.trim().toLowerCase()).filter(t => t.length > 0).join(",")
                                    if (tags !== (page.environment.tags || []).join(",")) changes.push(["tags", tags])
                                    if (descriptionField.text !== (page.environment.description || "")) changes.push(["description", descriptionField.text])
                                    if (notesField.text !== (page.environment.notes || "")) changes.push(["notes", notesField.text])
                                    page.manager.setEnvironmentFields(page.workloadId, changes)
                                }
                            }
                            Label {
                                objectName: "environmentFieldsReason"
                                Layout.fillWidth: true
                                wrapMode: Text.Wrap
                                textFormat: Text.PlainText
                                color: LavenderPalette.textMuted
                                visible: text.length > 0
                                text: page.settingReason("label")
                            }
                        }
                    }
                    Label {
                        objectName: "environmentUnavailable"
                        visible: page.known && page.environment.unavailable !== undefined
                        Layout.fillWidth: true
                        wrapMode: Text.Wrap
                        textFormat: Text.PlainText
                        color: LavenderPalette.textMuted
                        text: "The environments service did not describe this environment: " + (page.environment.unavailable || "")
                    }
                }
            }

            // Applications this container put in the desktop menu (Distrobox's export).
            ColumnLayout {
                id: applicationsPane
                property bool isContainer: page.known && !page.vmSupported
                property var apps: isContainer ? page.manager.exportedAppsFor(page.workloadId) : []
                onVisibleChanged: if (visible) apps = isContainer ? page.manager.exportedAppsFor(page.workloadId) : []
                Label {
                    Layout.fillWidth: true
                    visible: text.length > 0
                    text: page.boxMessage
                    textFormat: Text.PlainText
                    color: LavenderPalette.textPrimary
                    wrapMode: Text.Wrap
                }
                TextField {
                    id: desktopFile
                    objectName: "boxDesktopFile"
                    Layout.fillWidth: true
                    visible: page.nativeBox
                    enabled: !page.pendingBoxAction
                    placeholderText: "Guest file, e.g. /usr/share/applications/editor.desktop"
                    Accessible.name: "Desktop file inside the box"
                }
                Flow {
                    Layout.fillWidth: true
                    visible: page.nativeBox
                    enabled: !page.pendingBoxAction
                    spacing: 4
                    Button { text: "List exports"; onClicked: page.boxAction("list-apps") }
                    Button { text: "Export"; enabled: !!desktopFile.text; onClicked: page.boxAction("export-app", desktopFile.text) }
                    Button { text: "Remove launcher…"; enabled: !!desktopFile.text; onClicked: removeLauncher.open() }
                }
                Dialog {
                    id: removeLauncher
                    modal: true
                    title: "Remove launcher?"
                    width: Math.min(page.width, 400)
                    parent: Overlay.overlay
                    anchors.centerIn: parent
                    closePolicy: Popup.CloseOnEscape
                    onOpened: cancelRemoval.forceActiveFocus()
                    footer: DialogButtonBox {
                        Button { id: cancelRemoval; text: "Cancel"; DialogButtonBox.buttonRole: DialogButtonBox.RejectRole }
                        Button { text: "Remove launcher"; DialogButtonBox.buttonRole: DialogButtonBox.AcceptRole }
                    }
                    onAccepted: page.boxAction("unexport-app", desktopFile.text)
                    Label {
                        text: "Remove the desktop menu entry for " + desktopFile.text + " from " + (page.known ? page.detail.name : "") + "? The app stays installed."
                        textFormat: Text.PlainText
                        wrapMode: Text.Wrap
                    }
                }
                Label {
                    objectName: "applicationsEmpty"
                    visible: applicationsPane.apps.length === 0 && !page.boxMessage
                    Layout.fillWidth: true
                    wrapMode: Text.Wrap
                    color: LavenderPalette.textMuted
                    text: applicationsPane.isContainer
                          ? "No applications from this container were found in the desktop menu."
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
                    VmConfigStatus { visible: page.vmSupported && !page.vmConfigured }
                    Label { visible: page.vmConfigured && page.reported(page.vmReport.interfaces); text: "Configured network interfaces"; font.bold: true; font.pixelSize: LavenderPalette.fontSizeTitle; color: LavenderPalette.textPrimary }
                    VmInterfaces { visible: page.vmConfigured && page.reported(page.vmReport.interfaces); Layout.fillWidth: true }
                    Label {
                        objectName: "networkNotice"
                        visible: !page.vmSupported || (page.vmConfigured && !page.reported(page.vmReport.interfaces))
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                        color: LavenderPalette.textMuted
                        text: "Network configuration is not reported. See Isolation for observed access."
                    }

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
                        text: (page.vmSupported ? "The domain XML is" : "The container's create arguments are") + " not available with this version of the environment service."
                    }
                }
            }
            ScrollView {
                id: vmResourcesScroll
                clip: true
                contentWidth: availableWidth
                ColumnLayout {
                    width: vmResourcesScroll.availableWidth
                    spacing: LavenderPalette.spacing
                    Label { text: "Configured CPU and memory"; font.bold: true; font.pixelSize: LavenderPalette.fontSizeTitle; color: LavenderPalette.textPrimary }
                    VmConfigStatus { visible: !page.vmConfigured }
                    VmResources { visible: page.vmConfigured && page.vmResourceItems.length > 0; Layout.fillWidth: true }
                    Label { visible: page.vmConfigured && page.vmResourceItems.length === 0; text: "CPU and memory are not reported"; color: LavenderPalette.textMuted }
                }
            }
            ScrollView {
                id: vmStorageScroll
                clip: true
                contentWidth: availableWidth
                ColumnLayout {
                    width: vmStorageScroll.availableWidth
                    spacing: LavenderPalette.spacing
                    Label { text: "Configured storage"; font.bold: true; font.pixelSize: LavenderPalette.fontSizeTitle; color: LavenderPalette.textPrimary }
                    VmConfigStatus { visible: !page.vmConfigured }
                    VmDisks { visible: page.vmConfigured && page.reported(page.vmReport.disks); Layout.fillWidth: true }
                    Label { visible: page.vmConfigured && !page.reported(page.vmReport.disks); text: "Storage configuration is not reported"; color: LavenderPalette.textMuted }
                }
            }

        }
        }
    }
}
