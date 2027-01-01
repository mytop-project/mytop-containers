import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import QtQml.Models

// The applet's expanded view and the settings module's list share this one component.
Rectangle {
    id: view

    property var controller
    property bool allowEnrollment: false
    property bool picking: false
    /// The manager window's layout: a navigator with the selected environment's actions, instead of one card per environment.
    property bool managerLayout: false
    // The standalone manager keeps the navigator and the selected environment's workspace side by side.
    // KCM/panel and narrow windows keep the navigator with the selected environment's actions beneath it,
    // and the full Details page one step away.
    property bool inspectorEnabled: false
    readonly property bool inlineInspector: inspectorEnabled && managerLayout && width >= 820
    readonly property string unsupported: "Not available with this version of the environment service."
    function showInspectorSection(section) {
        if (inspector.active && inspector.item) {
            return inspector.item.showSection(section)
        }
        return false
    }
    readonly property var enrollment: controller ? controller.enrollment : ({})
    readonly property bool firstRun: allowEnrollment && !!controller && controller.connected
                                     && controller.model.count === 0 && !picking
    /// The picker button for a backend, and the first-run one. The two libvirt connections each have their own.
    function pickerButton(backend) {
        return backend === "LIBVIRT_QEMU_SESSION" ? discoverSessionButton : backend === "LIBVIRT_QEMU_SYSTEM" ? discoverSystemButton : discoverPodmanButton
    }
    function firstRunButton(backend) {
        return backend === "LIBVIRT_QEMU_SESSION" ? findFirstSessionButton : backend === "LIBVIRT_QEMU_SYSTEM" ? findFirstSystemButton : findFirstPodmanButton
    }
    function findEnvironments(backend) {
        picking = true
        controller.discoverExisting(backend)
        // The first-run button disappears; continue keyboard navigation in the picker.
        Qt.callLater(function() {
            if (view.picking)
                view.pickerButton(backend).forceActiveFocus()
        })
    }
    onEnrollmentChanged: if (enrollment.stage === "done") picking = false
    signal isolationRequested(string workloadId)
    signal viewerRequested(string workloadId, string which)
    signal detailsRequested(string workloadId)
    /// The toolbar's New, and the This computer row's settings (the Defaults page), for the window to handle.
    signal createRequested()
    signal hostRequested()

    /// Returns the keyboard to the selected row after Details or Create closes (the selection itself was never dropped).
    function restoreFocus() {
        if (managerLayout && !picking && envTable.count > 0) {
            envTable.syncCurrent()
            envTable.focusList()
        }
    }

    /// Puts the cursor in the search field (Ctrl+F in the manager).
    function focusSearch() {
        if (searchField.visible) searchField.forceActiveFocus()
    }

    implicitWidth: 360
    implicitHeight: 420
    color: LavenderPalette.surface

    /// Nothing the search or a filter allows is left, though environments exist.
    readonly property bool nothingMatches: !picking && !!controller && controller.model.count > 0
                                           && (searchField.text.trim().length > 0 || (managerLayout && (controller.filteredModel.stateFilter.length > 0 || controller.filteredModel.kindFilter.length > 0)))
                                           && (managerLayout ? envTable.count : workloads.count) === 0
    readonly property bool hasSelection: envTable.selectedIds.length > 0
    /// Independent of the items they place, so a slot and the item reparented into it never wait on each other's visibility.
    readonly property bool toolsWanted: allowEnrollment && !picking && !!controller && controller.model.count > 0
    readonly property bool headerWanted: managerLayout && !picking && hasSelection
    readonly property bool singleSelection: envTable.selectedIds.length === 1 && envTable.selectedId.length > 0
    /// The Details route and the inspector's General section are different places: the toolbar's Settings opens the embedded
    /// section when the inspector is showing, and the full page otherwise.
    function openSettings(workloadId) { if (!showInspectorSection("general")) detailsRequested(workloadId) }

    Column {
        id: mainColumn
        anchors.fill: parent
        anchors.margins: LavenderPalette.spacing
        spacing: LavenderPalette.spacing

        Label {
            objectName: "banner"
            visible: !!view.controller && !view.controller.connected
            width: parent.width
            wrapMode: Text.Wrap
            color: LavenderPalette.caution
            text: view.controller
                  ? (view.controller.error.length === 0 ? "Loading environments…" : view.controller.serviceDown
                     ? view.controller.error
                     : "Showing the last known state. " + (view.controller.error.length > 0 ? view.controller.error : "Waiting for the container service."))
                  : ""
        }
        Column {
            width: parent.width
            visible: !!view.controller && view.controller.lastResult.length > 0
            spacing: LavenderPalette.spacing / 2
            Label {
                objectName: "resultLabel"
                width: parent.width
                wrapMode: Text.Wrap
                color: !!view.controller && view.controller.lastResultIsError ? LavenderPalette.danger : LavenderPalette.textMuted
                text: view.controller ? view.controller.lastResult : ""
            }
            // What can be done about it, and the exact reason on request.
            Flow {
                width: parent.width
                spacing: LavenderPalette.spacing / 2
                visible: !!view.controller && (view.controller.lastResultAction.length > 0 || view.controller.lastResultDetail.length > 0)
                Button {
                    objectName: "resultActionButton"
                    visible: !!view.controller && view.controller.lastResultAction === "forceStop"
                    text: "Force stop"
                    onClicked: view.controller.askForceStop()
                }
                Button {
                    objectName: "resultDetailsButton"
                    visible: !!view.controller && view.controller.lastResultDetail.length > 0
                    text: details.visible ? "Hide details" : "Details"
                    onClicked: details.visible = !details.visible
                }
            }
            Label {
                id: details
                objectName: "resultDetailLabel"
                visible: false
                width: parent.width
                wrapMode: Text.Wrap
                color: LavenderPalette.textMuted
                font.pixelSize: LavenderPalette.fontSizeSmall
                text: view.controller ? view.controller.lastResultDetail : ""
            }
            Connections {
                target: view.controller
                // A new result closes the old result's details.
                function onLastResultChanged() { details.visible = false }
            }
        }
        Label {
            objectName: "emptyLabel"
            visible: view.firstRun || (!view.allowEnrollment && !!view.controller && view.controller.connected && view.controller.model.count === 0)
            width: parent.width
            wrapMode: Text.Wrap
            color: LavenderPalette.textMuted
            text: view.allowEnrollment ? "Find your environments" : "No containers or virtual machines yet. Add one in Settings."
            font.bold: view.allowEnrollment
            font.pixelSize: view.allowEnrollment ? LavenderPalette.fontSizeTitle : LavenderPalette.fontSizeSmall
        }
        Label {
            objectName: "firstRunHelp"
            visible: view.firstRun
            width: parent.width
            wrapMode: Text.Wrap
            color: LavenderPalette.textMuted
            text: "Nothing is enrolled yet. Search this user’s rootless Podman containers or libvirt user virtual machines. Searching won’t start, change, or enroll anything."
        }
        Flow {
            visible: view.firstRun
            width: parent.width
            spacing: LavenderPalette.spacing / 2
            enabled: !view.enrollment.busy
            Button {
                id: findFirstPodmanButton
                objectName: "findFirstPodman"
                text: "Find containers"
                onClicked: view.findEnvironments("ROOTLESS_PODMAN")
            }
            Button {
                id: findFirstSessionButton
                objectName: "findFirstSession"
                text: "Find virtual machines"
                onClicked: view.findEnvironments("LIBVIRT_QEMU_SESSION")
            }
            Button {
                id: findFirstSystemButton
                objectName: "findFirstSystem"
                text: "Find system virtual machines"
                onClicked: view.findEnvironments("LIBVIRT_QEMU_SYSTEM")
            }
        }
        Button {
            objectName: "retryConnection"
            visible: view.allowEnrollment && !!view.controller && !view.controller.connected && view.controller.error.length > 0
            text: "Retry connection"
            onClicked: view.controller.refresh()
        }
        Button {
            objectName: "addExisting"
            visible: view.allowEnrollment && !!view.controller && view.controller.connected && !view.firstRun
                     && (!view.inspectorEnabled || view.picking)
            enabled: !view.enrollment.busy
            text: view.picking ? "Back to environments" : "Find existing environments…"
            onClicked: {
                const backend = view.enrollment.backend
                view.picking = !view.picking
                if (!view.picking && view.firstRun)
                    Qt.callLater(function() {
                        if (view.firstRun)
                            view.firstRunButton(backend).forceActiveFocus()
                    })
            }
        }
        ScrollView {
            id: picker
            visible: view.picking && !!view.controller && view.controller.connected
            width: parent.width
            height: Math.max(0, parent.height - y)
            clip: true
            contentWidth: availableWidth
            Column {
                width: picker.availableWidth
                spacing: LavenderPalette.spacing
                Flow {
                    width: parent.width
                    spacing: LavenderPalette.spacing
                    visible: view.enrollment.stage !== "reloadFailed"
                    enabled: !view.enrollment.busy
                    Button {
                        id: discoverPodmanButton
                        objectName: "discoverPodman"
                        text: "Rootless Podman"
                        onClicked: view.controller.discoverExisting("ROOTLESS_PODMAN")
                    }
                    Button {
                        id: discoverSessionButton
                        objectName: "discoverSession"
                        text: "Libvirt user session"
                        onClicked: view.controller.discoverExisting("LIBVIRT_QEMU_SESSION")
                    }
                    Button {
                        id: discoverSystemButton
                        objectName: "discoverSystem"
                        text: "Libvirt system connection"
                        onClicked: view.controller.discoverExisting("LIBVIRT_QEMU_SYSTEM")
                    }
                }
                Label {
                    objectName: "discoveryMessage"
                    width: parent.width
                    wrapMode: Text.Wrap
                    textFormat: Text.PlainText
                    color: LavenderPalette.textPrimary
                    text: !view.enrollment.backend || view.enrollment.stage === "done"
                          ? "Choose a provider for this user. The libvirt system connection is opened with your own libvirt authorization; if libvirt refuses, it says so here."
                          : (view.enrollment.backend === "ROOTLESS_PODMAN" ? "Rootless Podman · shared host kernel"
                             : view.enrollment.backend === "LIBVIRT_QEMU_SYSTEM" ? "Libvirt · qemu:///system" : "Libvirt · qemu:///session")
                            + "\n" + view.enrollment.message
                }
                Button {
                    objectName: "retryDiscovery"
                    visible: ["error", "ready", "reloadFailed"].includes(view.enrollment.stage)
                    text: view.enrollment.stage === "reloadFailed" ? "Retry inventory reload" : "Search again"
                    onClicked: {
                        if (view.enrollment.stage === "reloadFailed") view.controller.retryInventoryReload()
                        else view.controller.discoverExisting(view.enrollment.backend)
                    }
                }
                Repeater {
                    model: view.enrollment.choices || []
                    Column {
                        required property var modelData
                        width: parent.width
                        Label {
                            width: parent.width
                            wrapMode: Text.WrapAnywhere
                            textFormat: Text.PlainText
                            color: LavenderPalette.textPrimary
                            text: parent.modelData.name + "\n" + parent.modelData.instance + "\nInventory ID  " + parent.modelData.id
                        }
                        Button {
                            objectName: "enrollExisting"
                            text: "Enroll"
                            enabled: !!view.controller && !view.controller.creating && !view.enrollment.busy
                            onClicked: view.controller.enrollExisting(parent.modelData.instance)
                        }
                    }
                }
            }
        }
        // Find and arrange environments once there are enough to need it. In the manager this row heads the navigator (search,
        // grouping and New); in the applet and Settings it stays above the list.
        Row {
            id: listTools
            objectName: "listTools"
            parent: view.managerLayout ? navigatorTools : mainColumn
            visible: view.toolsWanted
            width: parent ? parent.width : 0
            spacing: LavenderPalette.spacing / 2
            TextField {
                id: searchField
                objectName: "searchField"
                width: parent.width - groupChoice.width - (newButton.visible ? newButton.width + parent.spacing : 0) - parent.spacing
                placeholderText: "Search environments"
                Accessible.name: "Search environments"
                onTextChanged: workloads.query = text
                // Esc empties the search first, and hands the keys to the list; a second Esc leaves the page as before.
                Keys.onEscapePressed: event => {
                    if (text.length > 0) { text = ""; event.accepted = true }
                    else if (view.managerLayout && envTable.count > 0) { envTable.focusList(); event.accepted = true }
                    else event.accepted = false
                }
                Keys.onDownPressed: if (view.managerLayout && envTable.count > 0) envTable.focusList()
            }
            ComboBox {
                id: groupChoice
                objectName: "groupChoice"
                width: view.managerLayout ? 112 : Math.min(190, Math.max(110, Math.floor(parent.width * 0.34)))
                Accessible.name: "Group by"
                model: ["No grouping", "Group by group", "Group by kind", "Group by status", "Group by provider", "Group by isolation"]
                // Keep the full, descriptive menu entries while fitting the narrow navigator.
                displayText: view.managerLayout ? ["Group by", "Group", "Kind", "Status", "Provider", "Isolation"][currentIndex] : currentText
                readonly property string groupKey: ["none", "group", view.managerLayout ? "environmentKind" : "kind", "state", "provider", "isolation"][currentIndex]
                onActivated: workloads.groupBy = groupKey
            }
            // New environment (Ctrl+N), and the other ways in: enroll an environment that already exists.
            ToolButton {
                id: newButton
                objectName: "toolbarNew"
                visible: view.managerLayout
                height: searchField.height
                text: "+ New"
                padding: 4
                leftPadding: 8
                rightPadding: 8
                Accessible.name: "New environment"
                background: Rectangle {
                    radius: LavenderPalette.radius / 2
                    color: newButton.hovered ? LavenderPalette.lavender : LavenderPalette.lavenderSoft
                    border.width: newButton.activeFocus ? 1 : 0
                    border.color: LavenderPalette.lavender
                }
                contentItem: Label {
                    text: newButton.text
                    color: newButton.hovered ? LavenderPalette.textOnAccent : LavenderPalette.textPrimary
                    font.bold: true
                    horizontalAlignment: Text.AlignHCenter
                    verticalAlignment: Text.AlignVCenter
                }
                ToolTip.visible: hovered
                ToolTip.text: "New environment (Ctrl+N)"
                onClicked: newMenu.open()
                Menu {
                    id: newMenu
                    y: newButton.height
                    MenuItem { objectName: "menuNewEnvironment"; text: "New Environment"; enabled: !!view.controller && view.controller.connected; onTriggered: view.createRequested() }
                    MenuItem { text: "New Disposable\u2026"; enabled: false; ToolTip.visible: hovered; ToolTip.text: view.unsupported }
                    MenuItem { text: "New Template\u2026"; enabled: false; ToolTip.visible: hovered; ToolTip.text: view.unsupported }
                    MenuItem { text: "New Service Environment\u2026"; enabled: false; ToolTip.visible: hovered; ToolTip.text: view.unsupported }
                    MenuSeparator {}
                    MenuItem { objectName: "menuEnroll"; text: "Enroll Existing\u2026"; onTriggered: view.picking = true }
                    MenuItem { text: "Restore From Backup\u2026"; enabled: false; ToolTip.visible: hovered; ToolTip.text: view.unsupported }
                }
            }
        }
        // Search or a filter left nothing (applet and Settings).
        Label {
            id: noMatch
            objectName: "noMatchLabel"
            visible: !view.managerLayout && view.nothingMatches
            width: parent.width
            wrapMode: Text.Wrap
            color: LavenderPalette.textMuted
            text: searchField.text.trim().length > 0 ? "No environment matches \u201c" + searchField.text.trim() + "\u201d." : "No environments match."
        }
        SplitView {
            id: inventorySplit
            objectName: "inventorySplit"
            visible: view.managerLayout && !view.picking && !!view.controller && view.controller.model.count > 0
            orientation: Qt.Horizontal
            width: parent.width
            height: Math.max(0, parent.height - y)
            handle: Rectangle {
                implicitWidth: LavenderPalette.spacing / 2
                color: SplitHandle.pressed || SplitHandle.hovered ? LavenderPalette.lavender : LavenderPalette.surfaceRaised
            }

            // The navigator: search and New, the state filters, the sort strip and the environments. On a narrow window the
            // selected environment's header and actions sit under the list instead of beside it.
            ColumnLayout {
                id: navigator
                objectName: "environmentNavigator"
                SplitView.minimumWidth: view.inlineInspector ? 280 : 0
                SplitView.preferredWidth: view.inlineInspector ? Math.max(300, Math.min(380, inventorySplit.width * 0.32)) : inventorySplit.width
                SplitView.maximumWidth: view.inlineInspector ? Math.max(300, inventorySplit.width * 0.5) : Number.POSITIVE_INFINITY
                SplitView.fillWidth: !view.inlineInspector
                spacing: LavenderPalette.spacing / 2

                RowLayout {
                    visible: view.toolsWanted
                    Layout.fillWidth: true
                    Layout.leftMargin: LavenderPalette.spacing
                    Layout.rightMargin: LavenderPalette.spacing
                    Layout.topMargin: LavenderPalette.spacing
                    spacing: LavenderPalette.spacing
                    Label {
                        Layout.fillWidth: true
                        text: "Environments"
                        color: LavenderPalette.textPrimary
                        font.bold: true
                        font.pixelSize: LavenderPalette.fontSizeTitle + 2
                        Accessible.role: Accessible.Heading
                    }
                    Label {
                        text: view.controller ? String(view.controller.model.count) : ""
                        color: LavenderPalette.textMuted
                        font.pixelSize: LavenderPalette.fontSize
                    }
                }
                Item {
                    id: navigatorTools
                    Layout.fillWidth: true
                    Layout.topMargin: LavenderPalette.spacing / 2
                    implicitHeight: view.toolsWanted && listTools.parent === navigatorTools ? listTools.height : 0
                    visible: view.toolsWanted
                }
                // The state filters (tracker #1008 6.2.2): one at a time, All by default. The kind filters belong to the modes
                // that show kinds, and to whichever one is active.
                Flow {
                    objectName: "filterChips"
                    Layout.fillWidth: true
                    visible: view.allowEnrollment && !view.picking && !!view.controller && view.controller.model.count > 0
                    spacing: 2
                    Repeater {
                        model: [
                            { key: "all", title: "All" },
                            { key: "running", title: "Running" },
                            { key: "attention", title: "Needs attention" },
                            { key: "template", title: "Templates" },
                            { key: "disposable", title: "Disposables" },
                            { key: "service", title: "Services" }
                        ]
                        ToolButton {
                            required property var modelData
                            objectName: "chip_" + modelData.key
                            readonly property var filter: view.controller ? view.controller.filteredModel : null
                            readonly property bool kindChip: modelData.key === "template" || modelData.key === "disposable" || modelData.key === "service"
                            readonly property bool active: !!filter && (modelData.key === "all" ? filter.stateFilter.length === 0 && filter.kindFilter.length === 0
                                                                       : modelData.key === "running" || modelData.key === "attention" ? filter.stateFilter === modelData.key
                                                                       : filter.kindFilter === modelData.key)
                            visible: !kindChip || active
                            height: 26
                            padding: 4
                            leftPadding: 8
                            rightPadding: 8
                            text: modelData.title
                            font.pixelSize: LavenderPalette.fontSizeSmall
                            font.bold: active
                            Accessible.name: "Show " + modelData.title.toLowerCase()
                            Accessible.role: Accessible.RadioButton
                            Accessible.checked: active
                            // Drawn once, as a pill that fills when it is the filter in force.
                            background: Rectangle {
                                radius: height / 2
                                color: parent.active ? LavenderPalette.lavender : (parent.hovered ? LavenderPalette.lavenderSoft : "transparent")
                                border.width: parent.activeFocus ? 1 : 0
                                border.color: LavenderPalette.textPrimary
                            }
                            contentItem: Label {
                                text: parent.text
                                font: parent.font
                                color: parent.active ? LavenderPalette.textOnAccent : LavenderPalette.textPrimary
                                horizontalAlignment: Text.AlignHCenter
                                verticalAlignment: Text.AlignVCenter
                            }
                            onClicked: {
                                if (!filter) return
                                filter.stateFilter = modelData.key === "running" || modelData.key === "attention" ? modelData.key : ""
                                filter.kindFilter = kindChip ? modelData.key : ""
                            }
                        }
                    }
                    ToolButton {
                        id: kindFilterButton
                        objectName: "kindFilterMenuButton"
                        visible: !!view.controller && view.controller.uiMode !== "simple"
                        text: "Types ▾"
                        height: 26
                        padding: 4
                        leftPadding: 8
                        rightPadding: 8
                        font.pixelSize: LavenderPalette.fontSizeSmall
                        Accessible.name: "Filter by environment type"
                        onClicked: typeMenu.popup()
                        Menu {
                            id: typeMenu
                            objectName: "kindFilterMenu"
                            y: kindFilterButton.height
                            Instantiator {
                                model: [
                                    { key: "template", title: "Templates" },
                                    { key: "disposable", title: "Disposables" },
                                    { key: "service", title: "Services" }
                                ]
                                onObjectAdded: (index, object) => typeMenu.insertItem(index, object)
                                onObjectRemoved: (index, object) => typeMenu.removeItem(object)
                                delegate: MenuItem {
                                    required property var modelData
                                    objectName: "kindFilter_" + modelData.key
                                    text: modelData.title
                                    checkable: true
                                    checked: !!view.controller && view.controller.filteredModel.kindFilter === modelData.key
                                    onTriggered: {
                                        if (!view.controller) return
                                        const filter = view.controller.filteredModel
                                        const next = filter.kindFilter === modelData.key ? "" : modelData.key
                                        filter.stateFilter = ""
                                        filter.kindFilter = next
                                    }
                                }
                            }
                        }
                    }
                }
                // Search or a filter left nothing: say so, once, with the way back.
                ColumnLayout {
                    Layout.fillWidth: true
                    Layout.margins: LavenderPalette.spacing
                    visible: view.managerLayout && view.nothingMatches
                    spacing: LavenderPalette.spacing / 2
                    Label {
                        objectName: "navigatorNoMatch"
                        Layout.fillWidth: true
                        wrapMode: Text.Wrap
                        color: LavenderPalette.textMuted
                        text: searchField.text.trim().length > 0 ? "No environment matches “" + searchField.text.trim() + "”." : "No environments match."
                    }
                    Button {
                        objectName: "clearFilters"
                        text: "Clear Filters"
                        onClicked: {
                            searchField.text = ""
                            view.controller.filteredModel.stateFilter = ""
                            view.controller.filteredModel.kindFilter = ""
                        }
                    }
                }
                EnvironmentTable {
                    id: envTable
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    Layout.minimumHeight: 96
                    controller: view.controller
                    query: searchField.text
                    groupBy: view.managerLayout ? groupChoice.groupKey : "none"
                    onDetailsRequested: workloadId => view.detailsRequested(workloadId)
                    onActionMenuRequested: toolbar.openMenu()
                    onDeleteRequested: toolbar.askDelete()
                    onHostRequested: view.hostRequested()
                }
                // Narrow: the selected environment's header and actions, beneath the list.
                Item {
                    id: compactSlot
                    Layout.fillWidth: true
                    visible: !view.inlineInspector && view.headerWanted
                    implicitHeight: view.headerWanted && workspaceHeader.parent === compactSlot ? workspaceHeader.height : 0
                }
            }

            // The selected environment: a prominent header with its actions, then the inspector (identity, resources, isolation
            // and the settings sections). The full Details page is one step further and is a different place.
            Rectangle {
                id: inspectorPane
                objectName: "inspectorPane"
                visible: view.inlineInspector
                SplitView.minimumWidth: 400
                SplitView.fillWidth: true
                color: LavenderPalette.surface
                border.width: 1
                border.color: Qt.tint(LavenderPalette.surface, Qt.rgba(LavenderPalette.textMuted.r, LavenderPalette.textMuted.g, LavenderPalette.textMuted.b, 0.2))
                Accessible.role: Accessible.Pane
                Accessible.name: "Selected environment"

                ColumnLayout {
                    anchors.fill: parent
                    anchors.margins: LavenderPalette.spacing
                    spacing: LavenderPalette.spacing
                    Item {
                        id: paneHeaderSlot
                        Layout.fillWidth: true
                        implicitHeight: view.headerWanted && workspaceHeader.parent === paneHeaderSlot ? workspaceHeader.height : 0
                    }
                    Loader {
                        id: inspector
                        Layout.fillWidth: true
                        Layout.fillHeight: true
                        active: inspectorPane.visible && inventorySplit.visible && view.visible && view.singleSelection
                        sourceComponent: EnvironmentDetailsPage {
                            manager: view.controller
                            workloadId: envTable.selectedId
                            compact: true
                            // The header above already names the environment and holds its actions.
                            showHeader: false
                            onExpanded: view.detailsRequested(workloadId)
                        }
                    }
                    ColumnLayout {
                        Layout.alignment: Qt.AlignHCenter | Qt.AlignVCenter
                        Layout.fillWidth: true
                        Layout.fillHeight: true
                        visible: !inspector.active
                        spacing: LavenderPalette.spacing / 2
                        Item { Layout.fillHeight: true }
                        Label {
                            objectName: "workspacePlaceholder"
                            Layout.fillWidth: true
                            horizontalAlignment: Text.AlignHCenter
                            wrapMode: Text.Wrap
                            text: view.hasSelection ? "Select one environment to inspect it" : "Select an environment"
                            color: LavenderPalette.textPrimary
                            font.pixelSize: LavenderPalette.fontSizeTitle
                        }
                        Label {
                            Layout.fillWidth: true
                            horizontalAlignment: Text.AlignHCenter
                            wrapMode: Text.Wrap
                            color: LavenderPalette.textMuted
                            text: view.hasSelection ? "The actions above apply to each selected environment that can take them."
                                                    : "Ctrl+click or Shift+click selects several."
                        }
                        Item { Layout.fillHeight: true }
                    }
                }
            }
        }

        // The selected environment's header and actions: where it sits depends on the width (beside the navigator, or under it).
        Item {
            id: workspaceHeader
            objectName: "workspaceHeader"
            parent: view.inlineInspector ? paneHeaderSlot : compactSlot
            visible: view.headerWanted
            width: parent ? parent.width : 0
            height: headerColumn.implicitHeight + 2 * LavenderPalette.spacingLarge
            readonly property var env: toolbar.env
            readonly property bool known: toolbar.has && !toolbar.several && typeof env.name === "string" && env.name.length > 0
            Accessible.role: Accessible.Grouping
            Accessible.name: known ? "Selected environment " + env.name : "Selected environments"

            Rectangle {
                anchors.fill: parent
                radius: LavenderPalette.radius + 2
                color: LavenderPalette.surfaceRaised
                border.width: 1
                border.color: Qt.tint(LavenderPalette.surface, Qt.rgba(LavenderPalette.textMuted.r, LavenderPalette.textMuted.g, LavenderPalette.textMuted.b, 0.24))
                Accessible.ignored: true
            }
            ColumnLayout {
                id: headerColumn
                anchors.fill: parent
                anchors.margins: LavenderPalette.spacingLarge
                spacing: LavenderPalette.spacing
                RowLayout {
                    Layout.fillWidth: true
                    spacing: LavenderPalette.spacing
                    Rectangle {
                        Layout.preferredWidth: 40
                        Layout.preferredHeight: 40
                        Layout.alignment: Qt.AlignTop
                        radius: 8
                        color: LavenderPalette.lavenderSoft
                        Label {
                            anchors.centerIn: parent
                            text: workspaceHeader.known ? workspaceHeader.env.name.charAt(0).toUpperCase() : String(envTable.selectedIds.length)
                            font.bold: true
                            font.pixelSize: LavenderPalette.fontSizeTitle + 2
                            color: LavenderPalette.textPrimary
                            Accessible.ignored: true
                        }
                    }
                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 0
                        Label {
                            objectName: "inspectorTitle"
                            Layout.fillWidth: true
                            text: workspaceHeader.known ? workspaceHeader.env.name : envTable.selectedIds.length + " environments selected"
                            textFormat: Text.PlainText
                            elide: Text.ElideRight
                            color: LavenderPalette.textPrimary
                            font.bold: true
                            font.pixelSize: LavenderPalette.fontSizeTitle + 8
                        }
                        // What it is and how it is right now: kind, a shape and a word for the state, and the isolation.
                        Label {
                            objectName: "workspaceStatus"
                            Layout.fillWidth: true
                            visible: workspaceHeader.known
                            elide: Text.ElideRight
                            textFormat: Text.PlainText
                            color: workspaceHeader.known ? envTable.stateTone(workspaceHeader.env.workloadState) : LavenderPalette.textMuted
                            text: workspaceHeader.known
                                  ? envTable.stateGlyph(workspaceHeader.env.workloadState) + " " + workspaceHeader.env.stateLabel
                                    + " · " + workspaceHeader.env.environmentKindLabel + " · " + envTable.isolationGlyph(workspaceHeader.env.isolation) + " " + workspaceHeader.env.isolationLabel
                                  : ""
                            Accessible.name: workspaceHeader.known ? workspaceHeader.env.stateLabel + ", " + workspaceHeader.env.environmentKindLabel + ", " + workspaceHeader.env.isolationLabel : ""
                        }
                        Label {
                            objectName: "workspaceSelection"
                            Layout.fillWidth: true
                            visible: !workspaceHeader.known
                            wrapMode: Text.Wrap
                            color: LavenderPalette.textMuted
                            text: "Start, shut down or pause each one that can."
                        }
                    }
                    ToolButton {
                        objectName: "expandInspector"
                        visible: view.inlineInspector && workspaceHeader.known
                        Layout.alignment: Qt.AlignTop
                        text: "Details"
                        icon.name: "go-next"
                        display: AbstractButton.TextBesideIcon
                        Accessible.name: "Open the full details page"
                        ToolTip.visible: hovered
                        ToolTip.text: "Open the full details page"
                        onClicked: view.detailsRequested(envTable.selectedId)
                    }
                }
                EnvironmentToolbar {
                    id: toolbar
                    objectName: "environmentToolbar"
                    Layout.fillWidth: true
                    controller: view.controller
                    selectedId: envTable.selectedId
                    selectedIds: envTable.selectedIds
                    onDetailsRequested: workloadId => view.openSettings(workloadId)
                    onIsolationRequested: workloadId => view.isolationRequested(workloadId)
                }
            }
        }
        WorkloadList {
            id: workloads
            visible: !view.picking && !view.managerLayout
            width: parent.width
            height: parent.height - y
            controller: view.controller
            onIsolationRequested: workloadId => view.isolationRequested(workloadId)
            onDetailsRequested: workloadId => view.detailsRequested(workloadId)
            onViewerRequested: (workloadId, which) => {
                view.controller.openViewer(workloadId, which)
                view.viewerRequested(workloadId, which)
            }
        }
    }
}
