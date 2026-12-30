import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// The Environment Manager's one window (tracker #1016 section 1): a top navigation bar of the pages that work, the page and
// a status bar. Actions live in each page's own toolbar.
Item {
    id: frame
    required property var manager

    /// The page showing: environments, templates, activity or settings.
    property string currentPage: "environments"
    // An id from the earlier window, set from outside, becomes the page that took its place.
    onCurrentPageChanged: {
        if (currentPage === "providers") settingsTab = 1
        const page = pageFor(currentPage)
        if (page !== currentPage) currentPage = page
    }
    /// Below 760 px the navigation uses short labels under icons and the status bar steps aside (Lilac, small windows).
    readonly property bool narrow: width < 760

    // What the command line asked for. Applied once the inventory has loaded, and again by `apply()`.
    property string startEnvironment: ""
    property string startSection: ""
    property bool startCreate: false

    readonly property var pages: [
        { id: "environments", title: "Environments", icon: "computer" },
        { id: "templates", title: "Templates and images", shortTitle: "Templates", icon: "document-new-from-template" },
        { id: "activity", title: "Activity", icon: "view-history" },
        { id: "settings", title: "Settings", icon: "configure" }
    ]
    /// Page ids from the earlier ten-page window still open something sensible.
    function pageFor(id) {
        if (id === "providers" || id === "defaults" || id === "policy") return "settings"
        return indexOfPage(id) >= 0 ? id : "environments"
    }

    function indexOfPage(id) {
        for (let i = 0; i < pages.length; ++i) if (pages[i].id === id) return i
        return -1
    }
    /// The Settings tab showing: 0 UI mode, 1 Providers. The earlier Providers page opens the Providers tab.
    property int settingsTab: 0
    function showPage(id) {
        if (id === "providers") settingsTab = 1
        else if (id === "settings") settingsTab = 0
        currentPage = pageFor(id)
    }
    /// Applies the command-line request: a page, an environment (its page, on a section), or the create flow.
    function apply() {
        if (startCreate) {
            showPage("environments")
            environments.showBuild = false
            environments.creating = true
        } else if (startEnvironment.length > 0) {
            showPage("environments")
            environments.detailId = startEnvironment
        }
    }
    Component.onCompleted: apply()

    // The status bar's counts, recounted whenever the inventory changes.
    property var counts: manager.stateCounts()
    Connections {
        target: frame.manager.model
        function onDataChanged() { frame.counts = frame.manager.stateCounts() }
        function onModelReset() { frame.counts = frame.manager.stateCounts() }
        function onRowsInserted() { frame.counts = frame.manager.stateCounts() }
        function onRowsRemoved() { frame.counts = frame.manager.stateCounts() }
    }

    Repeater {
        model: frame.pages.length
        Item {
            required property int index
            Shortcut {
                sequence: "Alt+" + (index + 1)
                onActivated: frame.showPage(frame.pages[index].id)
            }
        }
    }

    // Declared first: keyboard focus goes navigation, page, status bar.
    ManagerNavBar {
        id: header
        z: 1
        objectName: "navBar"
        anchors.left: frame.left
        anchors.right: frame.right
        anchors.top: frame.top
        pages: frame.pages
        currentPage: frame.currentPage
        compact: frame.narrow
        badges: ({ environments: frame.counts.attention })
        onPageRequested: id => frame.showPage(id)
    }

    // The page. Environments stays built so its selection and scroll survive a visit elsewhere; the others load when shown.
    Rectangle {
        id: content
        objectName: "pageArea"
        color: LavenderPalette.surface
        anchors.left: frame.left
        anchors.right: frame.right
        anchors.top: header.bottom
        anchors.bottom: statusBar.visible ? statusBar.top : frame.bottom

        StackLayout {
            anchors.fill: parent
            currentIndex: frame.indexOfPage(frame.currentPage)

            EnvironmentsPage {
                id: environments
                manager: frame.manager
                framed: true
                startSection: frame.startSection
                onHostSettingsRequested: frame.showPage("settings")
                onSettingsRequested: frame.showPage("settings")
            }
            Loader {
                active: frame.currentPage === "templates"
                sourceComponent: TemplatesPage {
                    manager: frame.manager
                    onCreateRequested: image => { frame.showPage("environments"); environments.detailId = ""; environments.createImage = image; environments.showBuild = false; environments.creating = true }
                }
            }
            Loader {
                active: frame.currentPage === "activity"
                sourceComponent: ActivityPage {
                    manager: frame.manager
                    onEnvironmentRequested: id => { frame.showPage("environments"); environments.detailId = id }
                }
            }
            Loader {
                active: frame.currentPage === "settings"
                sourceComponent: SettingsPage {
                    manager: frame.manager
                    currentTab: frame.settingsTab
                    onTabChosen: index => frame.settingsTab = index
                }
            }
        }
    }

    // Status bar (6.1.2): the counts, each one a link to that filter, and the daemon connection. Hidden when narrow.
    Rectangle {
        id: statusBar
        z: 1
        objectName: "statusBar"
        visible: !frame.narrow
        anchors.left: frame.left
        anchors.right: frame.right
        anchors.bottom: frame.bottom
        height: statusRow.implicitHeight + LavenderPalette.spacing
        color: LavenderPalette.surface
        Rectangle { anchors.top: parent.top; width: parent.width; height: 1; color: LavenderPalette.textMuted; opacity: 0.25 }
        RowLayout {
            id: statusRow
            anchors.fill: parent
            anchors.leftMargin: LavenderPalette.spacing
            anchors.rightMargin: LavenderPalette.spacing
            spacing: LavenderPalette.spacing
            Repeater {
                model: [
                    { key: "running", word: "running", filter: "running" },
                    { key: "paused", word: "paused", filter: "paused" },
                    { key: "stopped", word: "stopped", filter: "stopped" },
                    { key: "attention", word: "needs attention", filter: "attention" }
                ]
                Label {
                    required property var modelData
                    required property int index
                    objectName: "statusCount"
                    visible: frame.counts[modelData.key] > 0 || (modelData.key !== "paused" && modelData.key !== "attention" && frame.counts.total > 0)
                    color: modelData.key === "attention" ? LavenderPalette.caution : LavenderPalette.textMuted
                    font.pixelSize: LavenderPalette.fontSizeSmall
                    font.underline: countMouse.containsMouse
                    text: frame.counts[modelData.key] + " " + modelData.word
                    MouseArea {
                        id: countMouse
                        anchors.fill: parent
                        hoverEnabled: true
                        cursorShape: Qt.PointingHandCursor
                        onClicked: { frame.showPage("environments"); environments.detailId = ""; environments.creating = false; frame.manager.filteredModel.stateFilter = modelData.filter }
                    }
                }
            }
            Label {
                objectName: "statusEmpty"
                visible: frame.counts.total === 0
                color: LavenderPalette.textMuted
                font.pixelSize: LavenderPalette.fontSizeSmall
                text: "No environments"
            }
            Item { Layout.fillWidth: true }
            Label {
                objectName: "daemonState"
                color: frame.manager.connected ? LavenderPalette.ok : (frame.manager.error.length === 0 ? LavenderPalette.textMuted : LavenderPalette.danger)
                font.pixelSize: LavenderPalette.fontSizeSmall
                text: frame.manager.connected ? "\u25cf Connected" : (frame.manager.error.length === 0 ? "\u25cc Connecting\u2026" : "\u25cb Not connected")
            }
            Label {
                objectName: "daemonDetails"
                visible: !frame.manager.connected && frame.manager.error.length > 0
                color: LavenderPalette.lavender
                font.pixelSize: LavenderPalette.fontSizeSmall
                font.underline: true
                text: "Details"
                MouseArea { anchors.fill: parent; cursorShape: Qt.PointingHandCursor; onClicked: frame.showPage("providers") }
            }
        }
    }
}
