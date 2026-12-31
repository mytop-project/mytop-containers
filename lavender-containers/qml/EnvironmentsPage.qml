import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// What the Environment Manager shows: the environments, with the ways to add one (create a new container or virtual machine,
// or enroll an existing one). Hosted by the manager window and by Settings.
ColumnLayout {
    id: environmentPage
    required property var manager
    /// Inside the manager window: the window draws the status bar and has a Providers page, so this page leaves them out.
    property bool framed: false
    /// The environment page's first section when opened from the command line.
    property string startSection: ""
    /// The table's "This computer" row asked for its settings: the window shows Defaults.
    signal hostSettingsRequested()
    /// The UI mode note asked for Settings.
    signal settingsRequested()
    /// An image to start the next Create from (Templates and images); cleared when Create closes.
    property string createImage: ""
    /// Advanced asked for the full container or VM form instead of the decision flow.
    property bool fullForm: false
    /// Whether the create page is showing instead of the list.
    property bool creating: false
    /// Open the create page on the build's progress or result instead of its first step.
    property bool showBuild: false
    /// The environment whose page is open; empty while the list shows.
    property string detailId: ""
    property string detailSection: ""
    // Coming back from Details or Create, the keyboard returns to the list with the same environment selected.
    onDetailIdChanged: if (detailId.length === 0) { detailSection = ""; Qt.callLater(listView.restoreFocus) }
    onCreatingChanged: if (!creating) Qt.callLater(listView.restoreFocus)
    readonly property var creation: manager.creation
    /// Whether the providers panel under the list is open.
    property bool providersOpen: false
    property string summary: manager.stateSummary()
    property var providers: manager.providerSummary()
    Connections {
        target: environmentPage.manager.model
        function onDataChanged() { environmentPage.recount() }
        function onModelReset() { environmentPage.recount() }
        function onRowsInserted() { environmentPage.recount() }
        function onRowsRemoved() { environmentPage.recount() }
    }
    function recount() { summary = manager.stateSummary(); providers = manager.providerSummary() }
    /// A build is running, or finished and not yet looked at.
    readonly property bool buildNotice: manager.creating || (!!creation && creation.define !== undefined && !creating)

    // The keys of a KDE list-and-detail app: Ctrl+N new, Ctrl+F search, Esc back.
    Shortcut {
        sequence: StandardKey.New
        enabled: environmentPage.manager.connected && !environmentPage.creating && environmentPage.detailId.length === 0
        onActivated: { environmentPage.showBuild = false; environmentPage.creating = true }
    }
    Shortcut {
        sequence: StandardKey.Find
        enabled: !environmentPage.creating && environmentPage.detailId.length === 0
        onActivated: listView.focusSearch()
    }
    Shortcut {
        sequence: "Escape"
        enabled: environmentPage.creating || environmentPage.detailId.length > 0
        onActivated: { environmentPage.creating = false; environmentPage.detailId = "" }
    }

    StackLayout {
        Layout.fillWidth: true
        Layout.fillHeight: true
        currentIndex: environmentPage.detailId.length > 0 ? 2 : (environmentPage.creating ? 1 : 0)

        ColumnLayout {
            RowLayout {
                Layout.fillWidth: true
                Layout.margins: LavenderPalette.spacing
                // In the window, the table's toolbar has New once there is a table; this button stays for the first run.
                visible: !environmentPage.framed || environmentPage.manager.model.count === 0
                Button {
                    objectName: "createEnvironment"
                    // A daemon that is not answering cannot create anything; the list below says why.
                    enabled: environmentPage.manager.connected
                    text: "+ New environment"
                    onClicked: { environmentPage.showBuild = false; environmentPage.creating = true }
                }
            }
            // A build that was closed or that failed stays visible here, so nothing disappears.
            Rectangle {
                objectName: "buildNotice"
                visible: environmentPage.manager.creating || (environmentPage.manager.lastResultIsError && !!environmentPage.creation && environmentPage.creation.define !== undefined)
                Layout.fillWidth: true
                Layout.margins: LavenderPalette.spacing
                implicitHeight: noticeRow.implicitHeight + 2 * LavenderPalette.spacing
                color: LavenderPalette.surfaceRaised
                radius: LavenderPalette.radius
                RowLayout {
                    id: noticeRow
                    anchors.fill: parent
                    anchors.margins: LavenderPalette.spacing
                    Label {
                        Layout.fillWidth: true
                        wrapMode: Text.Wrap
                        color: environmentPage.manager.creating ? LavenderPalette.textPrimary : LavenderPalette.danger
                        text: environmentPage.manager.creating ? "Creating " + (environmentPage.creation.name || "an environment") + "…"
                                                               : "Needs attention: " + (environmentPage.creation.name || "the environment") + " was not finished."
                    }
                    Button {
                        objectName: "viewBuild"
                        text: "View"
                        onClicked: { environmentPage.showBuild = true; environmentPage.creating = true }
                    }
                }
            }
            // A status-bar count narrowed the table; say so, with the way back to every state.
            RowLayout {
                objectName: "stateFilterBar"
                visible: environmentPage.manager.filteredModel.stateFilter.length > 0
                Layout.fillWidth: true
                Layout.leftMargin: LavenderPalette.spacing
                Layout.rightMargin: LavenderPalette.spacing
                Label {
                    Layout.fillWidth: true
                    color: LavenderPalette.textMuted
                    font.pixelSize: LavenderPalette.fontSizeSmall
                    wrapMode: Text.Wrap
                    text: "Showing only environments that are " + ({ running: "running", paused: "paused", stopped: "stopped", attention: "in need of attention" }[environmentPage.manager.filteredModel.stateFilter] || environmentPage.manager.filteredModel.stateFilter) + "."
                }
                Button {
                    objectName: "clearStateFilter"
                    flat: true
                    text: "Show All"
                    onClicked: environmentPage.manager.filteredModel.stateFilter = ""
                }
            }
            ContainersView {
                id: listView
                allowEnrollment: true
                managerLayout: true
                inspectorEnabled: environmentPage.framed
                Layout.fillWidth: true
                Layout.fillHeight: true
                controller: environmentPage.manager
                onIsolationRequested: workloadId => {
                    if (!listView.showInspectorSection("isolation")) {
                        if (environmentPage.framed) {
                            environmentPage.detailSection = "isolation"
                            environmentPage.detailId = workloadId
                        } else {
                            environmentPage.manager.loadIsolation(workloadId)
                        }
                    }
                }
                onDetailsRequested: workloadId => { environmentPage.detailSection = ""; environmentPage.detailId = workloadId }
                onCreateRequested: { environmentPage.showBuild = false; environmentPage.creating = true }
                onHostRequested: environmentPage.hostSettingsRequested()
            }
            // The status bar: how many environments, in which states, and the providers and host behind them.
            RowLayout {
                Layout.fillWidth: true
                Layout.leftMargin: LavenderPalette.spacing
                Layout.rightMargin: LavenderPalette.spacing
                // With nothing enrolled there is nothing to count, and the first-run page keeps its short keyboard path.
                visible: !environmentPage.framed && environmentPage.manager.connected && environmentPage.manager.model.count > 0
                Label {
                    objectName: "statusSummary"
                    Layout.fillWidth: true
                    elide: Text.ElideRight
                    color: LavenderPalette.textMuted
                    font.pixelSize: LavenderPalette.fontSizeSmall
                    text: environmentPage.summary
                }
                Button {
                    objectName: "providersToggle"
                    flat: true
                    text: environmentPage.providersOpen ? "Hide providers" : "Providers"
                    onClicked: {
                        environmentPage.providersOpen = !environmentPage.providersOpen
                        if (environmentPage.providersOpen) environmentPage.manager.loadCapabilities()
                    }
                }
            }
            // Providers: what runs the environments here, how many each holds, and what this host can offer. Equal, never ranked.
            Rectangle {
                objectName: "providersPanel"
                visible: environmentPage.providersOpen && !environmentPage.framed
                Layout.fillWidth: true
                Layout.margins: LavenderPalette.spacing
                implicitHeight: providersColumn.implicitHeight + 2 * LavenderPalette.spacing
                color: LavenderPalette.surfaceRaised
                radius: LavenderPalette.radius
                Column {
                    id: providersColumn
                    anchors.fill: parent
                    anchors.margins: LavenderPalette.spacing
                    spacing: LavenderPalette.spacing / 2
                    Repeater {
                        model: environmentPage.providers
                        Label {
                            required property var modelData
                            objectName: "providerLine"
                            width: parent.width
                            wrapMode: Text.Wrap
                            color: LavenderPalette.textPrimary
                            text: modelData.label + ": " + modelData.count + (modelData.count === 1 ? " environment" : " environments")
                        }
                    }
                    Label {
                        objectName: "hostError"
                        visible: !!environmentPage.manager.capabilities.hostError && environmentPage.manager.capabilities.hostError.length > 0
                        width: parent.width
                        wrapMode: Text.Wrap
                        color: LavenderPalette.caution
                        text: "The host probe says: " + environmentPage.manager.capabilities.hostError
                    }
                    Repeater {
                        model: [
                            ["KVM_DEVICE", "Hardware virtualization (KVM)"],
                            ["LIBVIRT_SESSION", "Libvirt user session"],
                            ["OVMF_UEFI", "UEFI firmware"],
                            ["SWTPM", "TPM emulation"],
                            ["VIRTIOFS", "Shared folders for VMs (virtiofs)"]
                        ]
                        Label {
                            required property var modelData
                            readonly property var cap: environmentPage.manager.capabilities.host ? environmentPage.manager.capabilities.host[modelData[0]] : undefined
                            objectName: "hostCapability"
                            visible: cap !== undefined
                            width: parent.width
                            wrapMode: Text.Wrap
                            color: cap && cap.status === "AVAILABLE" ? LavenderPalette.ok : LavenderPalette.textMuted
                            text: cap ? (cap.status === "AVAILABLE" ? "\u25cf " : "\u25cb ") + modelData[1] + ": " + (cap.status === "AVAILABLE" ? "available" : "not available") + (cap.detail ? " (" + cap.detail + ")" : "") : ""
                        }
                    }
                }
            }
            ScrollView {
                Layout.fillWidth: true
                // The list keeps the rest of the page; the isolation details never take more than 30% of it.
                Layout.preferredHeight: Math.min(220, environmentPage.height * 0.3)
                visible: !environmentPage.framed && environmentPage.manager.isolation.type !== undefined
                clip: true
                contentWidth: availableWidth
                ScrollBar.vertical.policy: ScrollBar.AlwaysOn
                IsolationView {
                    width: parent.width
                    panel: environmentPage.manager.isolation
                }
            }
        }

        // Built only while it is open, so the host is not probed until someone asks to create one. New environments are planned
        // by the decision flow (tracker #1016 section 3); the step-by-step forms remain for a build's progress and for Advanced's
        // "Every setting".
        Loader {
            id: createLoader
            active: environmentPage.creating
            sourceComponent: environmentPage.showBuild || environmentPage.fullForm ? fullCreate : planCreate
        }
        Component {
            id: planCreate
            PlanCreatePage {
                direct: false
                directAllowed: true
                manager: environmentPage.manager
                initialImage: environmentPage.createImage
                onClosed: { environmentPage.creating = false; environmentPage.createImage = "" }
                onFullFormRequested: environmentPage.fullForm = true
                onSettingsRequested: environmentPage.settingsRequested()
            }
        }
        Component {
            id: fullCreate
            CreateEnvironmentPage {
                manager: environmentPage.manager
                initialImage: environmentPage.createImage
                Component.onCompleted: if (environmentPage.showBuild) mode = "progress"
                onClosed: { environmentPage.creating = false; environmentPage.fullForm = false; environmentPage.createImage = "" }
                onEnrollRequested: listView.picking = true
            }
        }

        // One environment; built only while it is open.
        Loader {
            active: environmentPage.detailId.length > 0
            sourceComponent: EnvironmentDetailsPage {
                manager: environmentPage.manager
                workloadId: environmentPage.detailId
                section: environmentPage.detailSection.length > 0 ? environmentPage.detailSection : environmentPage.startSection
                onClosed: { environmentPage.detailId = ""; environmentPage.detailSection = "" }
            }
        }
    }

    // The UI mode pointer, at the foot of Create and of an environment's page (tracker #1016 section 2).
    ModeNote {
        Layout.fillWidth: true
        Layout.margins: LavenderPalette.spacing
        visible: environmentPage.framed && environmentPage.creating && (!createLoader.item || !createLoader.item.direct)
        onSettingsRequested: environmentPage.settingsRequested()
    }
}
