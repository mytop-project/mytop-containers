import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// Making a new environment: a container or a virtual machine. One page, shared by the Environment Manager window and the
// Settings module, so each presents the same flow and neither keeps its own copy of the forms.
ColumnLayout {
    id: createPage

    required property var manager
    /// For a narrow or touch presentation (Lilac). The forms are already a single column; this is the switch they will read.
    property bool compact: false
    /// Which kind to show first: "container" or "vm".
    property string initialKind: "container"
    signal closed()

    spacing: 0

    RowLayout {
        Layout.fillWidth: true
        Layout.margins: LavenderPalette.spacing
        Button {
            objectName: "createBack"
            text: "Back to environments"
            onClicked: createPage.closed()
        }
        Label {
            Layout.fillWidth: true
            text: "Create an environment"
            color: LavenderPalette.textPrimary
            font.bold: true
            elide: Text.ElideRight
        }
    }

    TabBar {
        id: kinds
        objectName: "createKinds"
        Layout.fillWidth: true
        currentIndex: createPage.initialKind === "vm" ? 1 : 0
        TabButton { objectName: "createContainerTab"; text: "Container" }
        TabButton { objectName: "createVmTab"; text: "Virtual machine" }
    }

    StackLayout {
        Layout.fillWidth: true
        Layout.fillHeight: true
        currentIndex: kinds.currentIndex

        ScrollView {
            id: containerScroll
            clip: true
            contentWidth: availableWidth
            ScrollBar.vertical.policy: ScrollBar.AlwaysOn
            CreateContainerForm {
                width: containerScroll.availableWidth
                controller: createPage.manager
                scroller: containerScroll.contentItem
                busy: createPage.manager.creating
                // Validates with the daemon, then runs its own integrated-create; the outcome shows below.
                onSubmitted: spec => createPage.manager.createContainer(spec.name, JSON.stringify(spec))
            }
        }

        ColumnLayout {
            CreationStatus {
                Layout.fillWidth: true
                controller: createPage.manager
            }
            CreateVmForm {
                Layout.fillWidth: true
                Layout.fillHeight: true
                controller: createPage.manager
                busy: createPage.manager.creating
                // Validates, defines, enrolls and refreshes the daemon's list, reporting each step.
                onSubmitted: spec => createPage.manager.createVm(spec.name, JSON.stringify(spec))
            }
        }
    }

    Label {
        objectName: "createResult"
        Layout.fillWidth: true
        Layout.margins: LavenderPalette.spacing
        visible: createPage.manager.lastResult.length > 0
        wrapMode: Text.Wrap
        color: createPage.manager.lastResultIsError ? LavenderPalette.danger : LavenderPalette.textMuted
        text: createPage.manager.lastResult
    }
}
