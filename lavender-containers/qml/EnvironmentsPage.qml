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

    StackLayout {
        Layout.fillWidth: true
        Layout.fillHeight: true
        currentIndex: environmentPage.creating ? 1 : 0

        ColumnLayout {
            RowLayout {
                Layout.fillWidth: true
                Layout.margins: LavenderPalette.spacing
                Button {
                    objectName: "createEnvironment"
                    // A daemon that is not answering cannot create anything; the list below says why.
                    enabled: environmentPage.manager.connected
                    text: "Create environment…"
                    onClicked: environmentPage.creating = true
                }
            }
            ContainersView {
                allowEnrollment: true
                Layout.fillWidth: true
                Layout.fillHeight: true
                controller: environmentPage.manager
                onIsolationRequested: workloadId => { environmentPage.manager.loadIsolation(workloadId) }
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
                onClosed: environmentPage.creating = false
            }
        }
    }
}
