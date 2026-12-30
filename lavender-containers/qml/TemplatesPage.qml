import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// Images actually reported by the local provider. "Create from this" opens the existing create form without changing the image.
Rectangle {
    id: page
    required property var manager
    signal createRequested(string image)

    color: LavenderPalette.surface
    Component.onCompleted: manager.loadLocalImages()

    ScrollView {
        anchors.fill: parent
        contentWidth: availableWidth
        ColumnLayout {
            width: parent.width
            spacing: LavenderPalette.spacing

            RowLayout {
                Layout.fillWidth: true
                Layout.margins: LavenderPalette.spacingLarge
                Label { Layout.fillWidth: true; text: "Local images"; font.bold: true; color: LavenderPalette.textPrimary }
                Button { text: "Refresh"; onClicked: page.manager.loadLocalImages() }
                Button { text: "New from image…"; onClicked: page.createRequested("") }
            }
            Label {
                visible: page.manager.localImages.length === 0
                Layout.fillWidth: true
                Layout.margins: LavenderPalette.spacingLarge
                wrapMode: Text.WordWrap
                color: LavenderPalette.textMuted
                text: "No local images reported. You can enter an image reference when creating an environment."
            }

            Repeater {
                model: page.manager.localImages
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
            property string imageRef: modelData.reference
            Layout.fillWidth: true
            Layout.leftMargin: LavenderPalette.spacing
            Layout.rightMargin: LavenderPalette.spacing
            Accessible.name: modelData.reference
            contentItem: RowLayout {
                spacing: LavenderPalette.spacing
                ColumnLayout {
                    Layout.fillWidth: true
                    spacing: 0
                    Label { Layout.fillWidth: true; elide: Text.ElideRight; color: LavenderPalette.textPrimary; text: modelData.reference }
                    Label {
                        Layout.fillWidth: true
                        elide: Text.ElideMiddle
                        color: LavenderPalette.textMuted
                        font.pixelSize: LavenderPalette.fontSizeSmall
                        text: modelData.size > 0 ? Math.round(modelData.size / 1048576) + " MiB · local" : "Local image"
                    }
                }
                Button {
                    objectName: "createFromImage"
                    text: "Create from this"
                    enabled: page.manager.connected
                    onClicked: page.createRequested(modelData.reference)
                }
            }
        }
    }
}
