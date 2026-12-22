import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// The Environment Manager's one window (tracker #1008 section 6.1): a sidebar of ten pages in five groups, a page header, the
// page and a status bar. Everything Qubes spreads over separate tools lives here.
Item {
    id: frame
    required property var manager

    /// The page showing, by id: environments, templates, services, devices, policy, defaults, updates, backups, activity, providers.
    property string currentPage: "environments"
    /// Collapsed to icons (Ctrl+B). Only on a wide window; a narrow one uses the drawer instead.
    property bool sidebarCollapsed: false
    /// Below 760 px the sidebar becomes a drawer opened from the header (6.1.3).
    readonly property bool narrow: width < 760
    property bool drawerOpen: false

    // What the command line asked for (6.1.4). Applied once the inventory has loaded, and again by `apply()`.
    property string startEnvironment: ""
    property string startSection: ""
    property bool startCreate: false

    readonly property var pages: [
        { id: "environments", title: "Environments", icon: "computer", group: "Manage",
          about: "" },
        { id: "templates", title: "Templates", icon: "document-new-from-template", group: "Manage",
          about: "Templates are the bases other environments start from. This page will list them, show which environments use each one, install new ones and move environments to another template." },
        { id: "services", title: "Services", icon: "network-workgroup", group: "Manage",
          about: "Service environments provide network, firewall, audio and USB to other environments. This page will show each role, which environment provides it, what depends on it, and offer one-click presets to split a role into its own environment." },
        { id: "devices", title: "Devices", icon: "drive-removable-media-usb", group: "Hardware",
          about: "This page will list this computer's USB, storage, camera, microphone and PCI devices, which environment holds each one, and the rules for attaching them automatically." },
        { id: "policy", title: "Policy", icon: "security-high", group: "Rules",
          about: "This page will set the security profile (Everyday by default), show every rule with the layer it comes from, edit your own rules, and test what a request would be told." },
        { id: "defaults", title: "Defaults", icon: "configure", group: "Rules",
          about: "This page will set what new environments get: the default template, network source, audio provider, label colour, and whether network and audio start merged with this computer or split into service environments." },
        { id: "updates", title: "Updates", icon: "system-software-update", group: "Maintenance",
          about: "This page will check templates and environments for updates, apply them as jobs, and set how often updates are checked." },
        { id: "backups", title: "Backups", icon: "document-save-all", group: "Maintenance",
          about: "This page will back environments up to a folder or a drive, inspect a backup, and restore environments from one." },
        { id: "activity", title: "Activity", icon: "view-history", group: "Diagnostics",
          about: "" },
        { id: "providers", title: "Providers", icon: "preferences-system-network-server", group: "Diagnostics",
          about: "" }
    ]

    function indexOfPage(id) {
        for (let i = 0; i < pages.length; ++i) if (pages[i].id === id) return i
        return -1
    }
    function showPage(id) {
        if (indexOfPage(id) < 0) return
        currentPage = id
        drawerOpen = false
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

    Shortcut {
        sequence: "Ctrl+B"
        onActivated: if (frame.narrow) frame.drawerOpen = !frame.drawerOpen; else frame.sidebarCollapsed = !frame.sidebarCollapsed
    }
    Repeater {
        model: 10
        Item {
            required property int index
            Shortcut {
                sequence: "Alt+" + ((index + 1) % 10)
                onActivated: frame.showPage(frame.pages[index].id)
            }
        }
    }

    // Declared first: keyboard focus goes sidebar, page header, page, status bar (6.15).
    ManagerSidebar {
        id: sidebar
        z: 3
        objectName: "sidebar"
        anchors.top: frame.top
        anchors.bottom: frame.bottom
        x: frame.narrow && !frame.drawerOpen ? -width : 0
        visible: !frame.narrow || frame.drawerOpen
        width: frame.narrow ? 220 : (frame.sidebarCollapsed ? 48 : 200)
        collapsed: !frame.narrow && frame.sidebarCollapsed
        pages: frame.pages
        currentPage: frame.currentPage
        badges: ({ environments: frame.counts.attention })
        onJobsRequested: { frame.showPage("environments"); environments.showBuild = true; environments.creating = true }
        jobsRunning: frame.manager.creating ? 1 : 0
        onPageRequested: id => frame.showPage(id)
    }

    // Page header: the drawer button on a narrow window, the collapse button on a wide one, and the page title.
    Rectangle {
        id: header
        z: 1
        objectName: "pageHeader"
        anchors.left: content.left
        anchors.right: frame.right
        anchors.top: frame.top
        height: headerRow.implicitHeight + LavenderPalette.spacing
        color: LavenderPalette.surface
        RowLayout {
            id: headerRow
            anchors.fill: parent
            anchors.leftMargin: LavenderPalette.spacing
            anchors.rightMargin: LavenderPalette.spacing
            ToolButton {
                objectName: "sidebarButton"
                icon.name: "application-menu"
                text: frame.narrow ? "Pages" : (frame.sidebarCollapsed ? "Expand Sidebar" : "Collapse Sidebar")
                display: AbstractButton.IconOnly
                ToolTip.visible: hovered
                ToolTip.text: text + " (Ctrl+B)"
                onClicked: if (frame.narrow) frame.drawerOpen = !frame.drawerOpen; else frame.sidebarCollapsed = !frame.sidebarCollapsed
            }
            Label {
                objectName: "pageTitle"
                Layout.fillWidth: true
                elide: Text.ElideRight
                color: LavenderPalette.textPrimary
                font.pixelSize: LavenderPalette.fontSizeTitle
                font.bold: true
                text: frame.pages[frame.indexOfPage(frame.currentPage)].title
            }
        }
        Rectangle { anchors.bottom: parent.bottom; width: parent.width; height: 1; color: LavenderPalette.textMuted; opacity: 0.25 }
    }

    // The page. Environments stays built so its selection and scroll survive a visit elsewhere; the others load when shown.
    Rectangle {
        id: content
        objectName: "pageArea"
        color: LavenderPalette.surface
        anchors.left: frame.narrow ? frame.left : sidebar.right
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
                onHostSettingsRequested: frame.showPage("defaults")
            }
            Loader { active: frame.currentPage === "templates"; sourceComponent: placeholder; property var page: frame.pages[1] }
            Loader { active: frame.currentPage === "services"; sourceComponent: placeholder; property var page: frame.pages[2] }
            Loader { active: frame.currentPage === "devices"; sourceComponent: placeholder; property var page: frame.pages[3] }
            Loader { active: frame.currentPage === "policy"; sourceComponent: placeholder; property var page: frame.pages[4] }
            Loader { active: frame.currentPage === "defaults"; sourceComponent: placeholder; property var page: frame.pages[5] }
            Loader { active: frame.currentPage === "updates"; sourceComponent: placeholder; property var page: frame.pages[6] }
            Loader { active: frame.currentPage === "backups"; sourceComponent: placeholder; property var page: frame.pages[7] }
            Loader {
                active: frame.currentPage === "activity"
                sourceComponent: ActivityPage {
                    manager: frame.manager
                    onEnvironmentRequested: id => { frame.showPage("environments"); environments.detailId = id }
                }
            }
            Loader {
                active: frame.currentPage === "providers"
                sourceComponent: ProvidersPage { manager: frame.manager }
            }
        }
        Component {
            id: placeholder
            PlaceholderPage {
                title: parent ? parent.page.title : ""
                about: parent ? parent.page.about : ""
            }
        }
    }

    // Status bar (6.1.2): the counts, each one a link to that filter, and the daemon connection. Hidden when narrow.
    Rectangle {
        id: statusBar
        z: 1
        objectName: "statusBar"
        visible: !frame.narrow
        anchors.left: content.left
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
    // The sidebar: docked on a wide window (200 px, or icons only), a drawer over the page on a narrow one.
    Rectangle {
        id: dimmer
        z: 2
        anchors.fill: parent
        visible: frame.narrow && frame.drawerOpen
        color: "black"
        opacity: 0.3
        MouseArea { anchors.fill: parent; onClicked: frame.drawerOpen = false }
    }
}
