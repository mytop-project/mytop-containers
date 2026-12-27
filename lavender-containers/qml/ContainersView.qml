import QtQuick
import QtQuick.Controls

// The applet's expanded view and the settings module's list share this one component.
Rectangle {
    id: view

    property var controller
    property bool allowEnrollment: false
    property bool picking: false
    /// The manager window's layout: a table with a toolbar acting on the selection, instead of one card per environment.
    property bool managerLayout: false
    readonly property var enrollment: controller ? controller.enrollment : ({})
    readonly property bool firstRun: allowEnrollment && !!controller && controller.connected
                                     && controller.model.count === 0 && !picking
    function findEnvironments(backend) {
        picking = true
        controller.discoverExisting(backend)
        // The first-run button disappears; continue keyboard navigation in the picker.
        Qt.callLater(function() {
            if (view.picking)
                (backend === "LIBVIRT_QEMU_SESSION" ? discoverSessionButton : discoverPodmanButton).forceActiveFocus()
        })
    }
    onEnrollmentChanged: if (enrollment.stage === "done") picking = false
    signal isolationRequested(string workloadId)
    signal viewerRequested(string workloadId, string which)
    signal detailsRequested(string workloadId)
    /// The toolbar's New, and the This computer row's settings (the Defaults page), for the window to handle.
    signal createRequested()
    signal hostRequested()

    /// Puts the cursor in the search field (Ctrl+F in the manager).
    function focusSearch() {
        if (searchField.visible) searchField.forceActiveFocus()
    }

    implicitWidth: 360
    implicitHeight: 420
    color: LavenderPalette.surface

    Column {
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
            enabled: !view.enrollment.busy
            text: view.picking ? "Back to environments" : "Find existing environments…"
            onClicked: {
                const backend = view.enrollment.backend
                view.picking = !view.picking
                if (!view.picking && view.firstRun)
                    Qt.callLater(function() {
                        if (view.firstRun)
                            (backend === "LIBVIRT_QEMU_SESSION" ? findFirstSessionButton : findFirstPodmanButton).forceActiveFocus()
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
                }
                Label {
                    objectName: "discoveryMessage"
                    width: parent.width
                    wrapMode: Text.Wrap
                    textFormat: Text.PlainText
                    color: LavenderPalette.textPrimary
                    text: !view.enrollment.backend || view.enrollment.stage === "done"
                          ? "Choose a provider for this user. System virtual machines are unsupported."
                          : (view.enrollment.backend === "ROOTLESS_PODMAN" ? "Rootless Podman · shared host kernel" : "Libvirt · qemu:///session")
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
        // Find and arrange environments once there are enough to need it (the manager window, not the applet).
        Row {
            objectName: "listTools"
            visible: view.allowEnrollment && !view.picking && !!view.controller && view.controller.model.count > 0
            width: parent.width
            spacing: LavenderPalette.spacing
            TextField {
                id: searchField
                objectName: "searchField"
                width: parent.width - groupChoice.width - (columnsButton.visible ? columnsButton.width + parent.spacing : 0) - parent.spacing
                placeholderText: "Search environments"
                Accessible.name: "Search environments"
                onTextChanged: workloads.query = text
            }
            ComboBox {
                id: groupChoice
                objectName: "groupChoice"
                width: 190
                Accessible.name: "Group by"
                model: ["No grouping", "Group by group", "Group by kind", "Group by status", "Group by provider", "Group by isolation"]
                readonly property string groupKey: ["none", "group", view.managerLayout ? "environmentKind" : "kind", "state", "provider", "isolation"][currentIndex]
                onActivated: workloads.groupBy = groupKey
            }
            Button {
                id: columnsButton
                objectName: "columnsButton"
                visible: view.managerLayout
                text: "Columns"
                onClicked: envTable.openColumnsMenu()
            }
        }
        // The filter chips (tracker #1008 6.2.2): one at a time, All by default.
        Flow {
            objectName: "filterChips"
            visible: view.managerLayout && view.allowEnrollment && !view.picking && !!view.controller && view.controller.model.count > 0
            width: parent.width
            spacing: LavenderPalette.spacing / 2
            Repeater {
                model: [
                    { key: "all", title: "All" },
                    { key: "running", title: "Running" },
                    { key: "template", title: "Templates" },
                    { key: "disposable", title: "Disposables" },
                    { key: "service", title: "Services" },
                    { key: "attention", title: "Needs Attention" }
                ]
                Button {
                    required property var modelData
                    objectName: "chip_" + modelData.key
                    readonly property var filter: view.controller ? view.controller.filteredModel : null
                    readonly property bool active: !!filter && (modelData.key === "all" ? filter.stateFilter.length === 0 && filter.kindFilter.length === 0
                                                               : modelData.key === "running" || modelData.key === "attention" ? filter.stateFilter === modelData.key
                                                               : filter.kindFilter === modelData.key)
                    checkable: true
                    checked: active
                    flat: !active
                    text: modelData.title
                    Accessible.name: "Show " + modelData.title.toLowerCase()
                    onClicked: {
                        if (!filter) return
                        filter.stateFilter = modelData.key === "running" || modelData.key === "attention" ? modelData.key : ""
                        filter.kindFilter = modelData.key === "template" || modelData.key === "disposable" || modelData.key === "service" ? modelData.key : ""
                    }
                }
            }
        }
        Label {
            id: noMatch
            objectName: "noMatchLabel"
            visible: !view.picking && (searchField.text.trim().length > 0 || (view.managerLayout && !!view.controller && (view.controller.filteredModel.stateFilter.length > 0 || view.controller.filteredModel.kindFilter.length > 0)))
                     && (view.managerLayout ? envTable.count : workloads.count) === 0 && !!view.controller && view.controller.model.count > 0
            width: parent.width
            wrapMode: Text.Wrap
            color: LavenderPalette.textMuted
            text: searchField.text.trim().length > 0 ? "No environment matches \u201c" + searchField.text.trim() + "\u201d." : "No environments match."
        }
        Button {
            objectName: "clearFilters"
            visible: view.managerLayout && noMatch.visible
            text: "Clear Filters"
            onClicked: {
                searchField.text = ""
                view.controller.filteredModel.stateFilter = ""
                view.controller.filteredModel.kindFilter = ""
            }
        }
        EnvironmentToolbar {
            id: toolbar
            objectName: "environmentToolbar"
            visible: view.managerLayout && !view.picking && !!view.controller && view.controller.model.count > 0
            width: parent.width
            controller: view.controller
            selectedId: envTable.selectedId
            selectedIds: envTable.selectedIds
            onCreateRequested: view.createRequested()
            onEnrollRequested: view.picking = true
            onDetailsRequested: workloadId => view.detailsRequested(workloadId)
            onIsolationRequested: workloadId => view.isolationRequested(workloadId)
        }
        EnvironmentTable {
            id: envTable
            visible: view.managerLayout && !view.picking && !!view.controller && view.controller.model.count > 0
            width: parent.width
            height: parent.height - y
            controller: view.controller
            query: searchField.text
            groupBy: view.managerLayout ? groupChoice.groupKey : "none"
            onDetailsRequested: workloadId => view.detailsRequested(workloadId)
            onActionMenuRequested: toolbar.openMenu()
            onDeleteRequested: toolbar.askDelete()
            onHostRequested: view.hostRequested()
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
