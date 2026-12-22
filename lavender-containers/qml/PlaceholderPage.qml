import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// A page whose backend the environment service does not have yet (tracker #1008 9.5): the page is in the sidebar from the
// first build, says what it will do, and says plainly that this version of the service cannot do it yet.
Rectangle {
    id: page
    property string title: ""
    /// What the page will do once the service supports it.
    property string about: ""

    color: LavenderPalette.surface
    objectName: "placeholderPage"

    ColumnLayout {
        anchors.centerIn: parent
        width: Math.min(parent.width - 4 * LavenderPalette.spacing, 520)
        spacing: LavenderPalette.spacing
        Label {
            objectName: "placeholderTitle"
            Layout.fillWidth: true
            horizontalAlignment: Text.AlignHCenter
            wrapMode: Text.Wrap
            color: LavenderPalette.textPrimary
            font.pixelSize: LavenderPalette.fontSizeTitle
            font.bold: true
            text: page.title
        }
        Label {
            objectName: "placeholderNotice"
            Layout.fillWidth: true
            horizontalAlignment: Text.AlignHCenter
            wrapMode: Text.Wrap
            color: LavenderPalette.caution
            text: "Not available with this version of the environment service."
        }
        Label {
            objectName: "placeholderAbout"
            Layout.fillWidth: true
            horizontalAlignment: Text.AlignHCenter
            wrapMode: Text.Wrap
            color: LavenderPalette.textMuted
            text: page.about
        }
    }
}
