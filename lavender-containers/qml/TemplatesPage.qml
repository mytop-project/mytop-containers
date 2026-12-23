import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// Templates and images (tracker #1016 section 1): the base images the plan contract suggests. "Create from this" opens Create
// with that image; nothing here changes an image. Images already on this computer join the list once the environment service
// can report them; this window does not run Podman itself.
Rectangle {
    id: page
    required property var manager
    signal createRequested(string image)

    color: LavenderPalette.surface

    ScrollView {
        anchors.fill: parent
        contentWidth: availableWidth
        ColumnLayout {
            width: parent.width
            spacing: LavenderPalette.spacing

            Label {
                Layout.fillWidth: true
                Layout.margins: LavenderPalette.spacingLarge
                Layout.bottomMargin: 0
                wrapMode: Text.WordWrap
                color: LavenderPalette.textMuted
                text: "Images are what a new container starts from. Pick one to create an environment from it; you can still change everything before it is made."
            }

            Label {
                objectName: "catalogHeading"
                Layout.leftMargin: LavenderPalette.spacingLarge
                color: LavenderPalette.textMuted
                font.pixelSize: LavenderPalette.fontSizeSmall
                font.bold: true
                text: "SUGGESTED"
            }
            Repeater {
                model: page.manager.imageCatalog
                delegate: imageRow
            }

            Item { Layout.preferredHeight: LavenderPalette.spacingLarge }
        }
    }

    Component {
        id: imageRow
        ItemDelegate {
            required property var modelData
            objectName: "imageRow"
            property string imageRef: modelData.ref
            Layout.fillWidth: true
            Layout.leftMargin: LavenderPalette.spacing
            Layout.rightMargin: LavenderPalette.spacing
            Accessible.name: modelData.name + ", " + modelData.ref
            contentItem: RowLayout {
                spacing: LavenderPalette.spacing
                ColumnLayout {
                    Layout.fillWidth: true
                    spacing: 0
                    Label { Layout.fillWidth: true; elide: Text.ElideRight; color: LavenderPalette.textPrimary; text: modelData.name }
                    Label {
                        Layout.fillWidth: true
                        elide: Text.ElideMiddle
                        color: LavenderPalette.textMuted
                        font.pixelSize: LavenderPalette.fontSizeSmall
                        text: modelData.note && modelData.note !== modelData.name ? modelData.note + "  \u00b7  " + modelData.ref : modelData.ref
                    }
                }
                Button {
                    objectName: "createFromImage"
                    text: "Create from this"
                    enabled: page.manager.connected
                    onClicked: page.createRequested(modelData.ref)
                }
            }
        }
    }
}
