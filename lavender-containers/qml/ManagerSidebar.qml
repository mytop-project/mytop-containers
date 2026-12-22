import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import QtQuick.Controls.impl

// The manager's sidebar (tracker #1008 6.1.1): a places-style list of the ten pages under five small-caps headings, with a
// count badge where a page has something waiting, and the Jobs button at the bottom. Collapsed, it shows icons only.
Rectangle {
    id: sidebar

    property var pages: []
    property string currentPage: ""
    property bool collapsed: false
    /// Badge counts by page id; a missing or zero count shows no badge.
    property var badges: ({})
    property int jobsRunning: 0
    signal pageRequested(string id)
    signal jobsRequested()

    color: LavenderPalette.surfaceRaised
    Accessible.role: Accessible.Pane
    Accessible.name: "Pages"

    ColumnLayout {
        anchors.fill: parent
        spacing: 0

        ListView {
            id: list
            objectName: "sidebarList"
            Layout.fillWidth: true
            Layout.fillHeight: true
            Layout.topMargin: LavenderPalette.spacing
            clip: true
            activeFocusOnTab: true
            keyNavigationEnabled: true
            model: sidebar.pages
            currentIndex: {
                for (let i = 0; i < sidebar.pages.length; ++i) if (sidebar.pages[i].id === sidebar.currentPage) return i
                return -1
            }
            Keys.onReturnPressed: if (currentIndex >= 0) sidebar.pageRequested(sidebar.pages[currentIndex].id)
            Keys.onSpacePressed: if (currentIndex >= 0) sidebar.pageRequested(sidebar.pages[currentIndex].id)
            Keys.onUpPressed: { decrementCurrentIndex(); sidebar.pageRequested(sidebar.pages[currentIndex].id) }
            Keys.onDownPressed: { incrementCurrentIndex(); sidebar.pageRequested(sidebar.pages[currentIndex].id) }
            delegate: Column {
                id: holder
                required property var modelData
                required property int index
                width: ListView.view.width
                // A small-caps heading above the first page of each group.
                Label {
                    objectName: "sidebarHeading"
                    width: parent.width
                    visible: !sidebar.collapsed && (holder.index === 0 || sidebar.pages[holder.index - 1].group !== holder.modelData.group)
                    leftPadding: LavenderPalette.spacingLarge
                    topPadding: holder.index === 0 ? 0 : LavenderPalette.spacing
                    bottomPadding: 2
                    font.capitalization: Font.SmallCaps
                    font.pixelSize: LavenderPalette.fontSizeSmall
                    font.bold: true
                    color: LavenderPalette.textMuted
                    text: holder.modelData.group
                }
                ItemDelegate {
                    id: entry
                    readonly property var modelData: holder.modelData
                    readonly property int index: holder.index
                    readonly property bool current: sidebar.currentPage === modelData.id
                    readonly property int badge: sidebar.badges[modelData.id] || 0
                    objectName: "sidebarItem"
                    property string pageId: modelData.id
                    width: holder.width
                    highlighted: current
                    focusPolicy: Qt.NoFocus
                    icon.name: modelData.icon
                    text: modelData.title
                    display: sidebar.collapsed ? AbstractButton.IconOnly : AbstractButton.TextBesideIcon
                    ToolTip.visible: sidebar.collapsed && hovered
                    ToolTip.text: modelData.title + " (Alt+" + ((index + 1) % 10) + ")"
                    Accessible.name: modelData.title + (badge > 0 ? ", " + badge + " waiting" : "")
                    onClicked: sidebar.pageRequested(modelData.id)
                    contentItem: RowLayout {
                        spacing: LavenderPalette.spacing
                        IconImage {
                            name: entry.modelData.icon
                            sourceSize.width: 16
                            sourceSize.height: 16
                            Layout.preferredWidth: 16
                            Layout.preferredHeight: 16
                            Layout.alignment: sidebar.collapsed ? Qt.AlignHCenter : Qt.AlignVCenter
                            color: entry.current ? LavenderPalette.textOnAccent : LavenderPalette.textPrimary
                        }
                        Label {
                            Layout.fillWidth: true
                            visible: !sidebar.collapsed
                            elide: Text.ElideRight
                            text: entry.text
                            color: entry.current ? LavenderPalette.textOnAccent : LavenderPalette.textPrimary
                        }
                        Label {
                            objectName: "sidebarBadge"
                            visible: entry.badge > 0 && !sidebar.collapsed
                            text: "(" + entry.badge + ")"
                            color: entry.current ? LavenderPalette.textOnAccent : LavenderPalette.caution
                            font.pixelSize: LavenderPalette.fontSizeSmall
                        }
                        Label {
                            // Icons only: the first letter stands in when the icon theme has no such icon.
                            visible: sidebar.collapsed
                            Layout.alignment: Qt.AlignHCenter
                            text: entry.text.charAt(0)
                            font.bold: true
                            color: entry.current ? LavenderPalette.textOnAccent : LavenderPalette.textPrimary
                        }
                    }
                    background: Rectangle {
                        color: entry.current ? LavenderPalette.lavender : (entry.hovered ? LavenderPalette.lavenderSoft : "transparent")
                        radius: LavenderPalette.radius / 2
                        anchors.fill: parent
                        anchors.leftMargin: 4
                        anchors.rightMargin: 4
                        border.width: list.activeFocus && list.currentIndex === entry.index ? 1 : 0
                        border.color: LavenderPalette.textPrimary
                    }
                }
            }
        }

        // Jobs (6.13): hidden until a job ran in this window.
        Button {
            objectName: "jobsButton"
            visible: sidebar.jobsRunning > 0
            Layout.fillWidth: true
            Layout.margins: LavenderPalette.spacing
            flat: true
            text: sidebar.collapsed ? String(sidebar.jobsRunning) : "Jobs: " + sidebar.jobsRunning
            Accessible.name: "Jobs, " + sidebar.jobsRunning + " running"
            onClicked: sidebar.jobsRequested()
        }
    }
}
