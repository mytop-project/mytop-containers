import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// The manager's top navigation (tracker #1016 section 1): one icon-and-label button per page that works. Narrow windows show evenly spaced labeled tabs, retaining the full accessible name and tooltip. Actions live in each page's own toolbar, not here.
Rectangle {
    id: bar

    property var pages: []
    property string currentPage: ""
    property bool compact: false
    /// Badge counts by page id; a missing or zero count shows no badge.
    property var badges: ({})
    signal pageRequested(string id)

    color: LavenderPalette.surface
    implicitHeight: row.implicitHeight + LavenderPalette.spacing
    Accessible.role: Accessible.PageTabList
    Accessible.name: "Pages"

    RowLayout {
        id: row
        anchors.left: parent.left
        anchors.right: parent.right
        anchors.verticalCenter: parent.verticalCenter
        anchors.leftMargin: LavenderPalette.spacing
        anchors.rightMargin: LavenderPalette.spacing
        spacing: LavenderPalette.spacing / 2
        Label {
            visible: !bar.compact
            text: "Environment Manager"
            color: LavenderPalette.textPrimary
            font.bold: true
            font.pixelSize: LavenderPalette.fontSizeTitle + 1
            rightPadding: LavenderPalette.spacing
            Accessible.role: Accessible.Heading
        }
        Rectangle {
            visible: !bar.compact
            Layout.preferredWidth: 1
            Layout.preferredHeight: 24
            color: LavenderPalette.textMuted
            opacity: 0.25
        }
        Repeater {
            model: bar.pages
            ToolButton {
                id: button
                required property var modelData
                required property int index
                objectName: "navItem"
                property string pageId: modelData.id
                readonly property int badge: bar.badges[modelData.id] || 0
                checkable: true
                focusPolicy: Qt.StrongFocus
                activeFocusOnTab: true
                checked: bar.currentPage === modelData.id
                autoExclusive: false
                icon.name: modelData.icon
                text: bar.compact && modelData.shortTitle ? modelData.shortTitle : modelData.title
                display: bar.compact ? AbstractButton.TextUnderIcon : AbstractButton.TextBesideIcon
                Layout.fillWidth: bar.compact
                Layout.preferredWidth: bar.compact ? 1 : implicitWidth
                Layout.minimumWidth: bar.compact ? 44 : implicitWidth
                font.pixelSize: bar.compact ? LavenderPalette.fontSizeSmall : LavenderPalette.fontSize
                background: Rectangle {
                    radius: LavenderPalette.radius / 2
                    color: button.checked ? LavenderPalette.lavenderSoft : (button.hovered ? LavenderPalette.surfaceRaised : "transparent")
                }
                Rectangle {
                    visible: button.checked
                    anchors.bottom: parent.bottom
                    anchors.horizontalCenter: parent.horizontalCenter
                    width: Math.min(parent.width - 12, 64)
                    height: 2
                    color: LavenderPalette.lavender
                }
                Accessible.role: Accessible.PageTab
                Accessible.name: modelData.title + (badge > 0 ? ", " + badge + " need attention" : "")
                ToolTip.visible: hovered && bar.compact
                ToolTip.text: modelData.title + " (Alt+" + (index + 1) + ")"
                onClicked: { checked = Qt.binding(() => bar.currentPage === modelData.id); bar.pageRequested(modelData.id) }
                Rectangle {
                    objectName: "navBadge"
                    visible: button.badge > 0
                    anchors.top: parent.top
                    anchors.right: parent.right
                    width: Math.max(16, badgeText.implicitWidth + 8)
                    height: 16
                    radius: 8
                    color: LavenderPalette.caution
                    Label {
                        id: badgeText
                        anchors.centerIn: parent
                        color: "white"
                        font.pixelSize: LavenderPalette.fontSizeSmall
                        text: button.badge
                    }
                }
            }
        }
        Item { visible: !bar.compact; Layout.fillWidth: true }
    }
    Rectangle { anchors.bottom: parent.bottom; width: parent.width; height: 1; color: LavenderPalette.textMuted; opacity: 0.25 }
}
