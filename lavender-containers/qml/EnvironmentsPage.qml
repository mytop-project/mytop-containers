import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// What the Environment Manager shows: the environments, with the ways to add one (create a new container or virtual machine,
// or enroll an existing one). Hosted by the manager window and by Settings.
ColumnLayout {
    id: environmentPage
    required property var manager
    /// Whether the create page is showing instead of the list.
    property bool creating: false
    /// Open the create page on the build's progress or result instead of its first step.
    property bool showBuild: false
    /// The environment whose page is open; empty while the list shows.
    property string detailId: ""
    readonly property var creation: manager.creation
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
            ContainersView {
                id: listView
                allowEnrollment: true
                managerLayout: true
                Layout.fillWidth: true
                Layout.fillHeight: true
                controller: environmentPage.manager
                onIsolationRequested: workloadId => { environmentPage.manager.loadIsolation(workloadId) }
                onDetailsRequested: workloadId => { environmentPage.detailId = workloadId }
            }
            ScrollView {
                Layout.fillWidth: true
                // The list keeps the rest of the page; the isolation details never take more than 30% of it.
                Layout.preferredHeight: Math.min(220, environmentPage.height * 0.3)
                visible: environmentPage.manager.isolation.type !== undefined
                clip: true
                contentWidth: availableWidth
                ScrollBar.vertical.policy: ScrollBar.AlwaysOn
                IsolationView {
                    width: parent.width
                    panel: environmentPage.manager.isolation
                }
            }
        }

        // Built only while it is open, so the host is not probed for VM capabilities until someone asks to create one.
        Loader {
            active: environmentPage.creating
            sourceComponent: CreateEnvironmentPage {
                manager: environmentPage.manager
                Component.onCompleted: if (environmentPage.showBuild) mode = "progress"
                onClosed: environmentPage.creating = false
                onEnrollRequested: listView.picking = true
            }
        }

        // One environment; built only while it is open.
        Loader {
            active: environmentPage.detailId.length > 0
            sourceComponent: EnvironmentDetailsPage {
                manager: environmentPage.manager
                workloadId: environmentPage.detailId
                onClosed: environmentPage.detailId = ""
            }
        }
    }
}
