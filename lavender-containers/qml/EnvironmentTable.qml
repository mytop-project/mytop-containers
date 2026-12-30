import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// The environments as a table (tracker #1008 6.2.3), one row each: label chip with the isolation glyph, name, state, kind,
// isolation and provider, with Template, Network and Group behind the header's Columns menu. Click selects; Ctrl+click and
// Shift+click select several; Ctrl+A selects all. Double click or Enter opens the environment's page, Space starts or shuts
// down the focused row, Delete asks to delete it, right click opens the actions. The column headers sort. Status is always a
// shape and a word, never colour alone. A pinned "This computer" row sits on top when nothing narrows the list.
Rectangle {
    id: table

    property var controller
    property bool concise: false
    readonly property bool narrowColumns: width < 580
    /// The environment the toolbar acts on when one is needed: the last one clicked. Empty when nothing is selected.
    property string selectedId: ""
    /// Every selected environment, in the order they were picked.
    property var selectedIds: []
    signal detailsRequested(string workloadId)
    signal actionMenuRequested(string workloadId)
    signal deleteRequested(string workloadId)
    /// The "This computer" row's settings: the Defaults page.
    signal hostRequested()

    /// Narrow to what matches and keep like with like together, as the list does.
    property string query: ""
    property string groupBy: "none"
    property string sortBy: "name"
    property bool sortDescending: false
    readonly property int count: list.count

    /// The columns, in order. `shown` is the person's choice from the Columns menu; Label and Name cannot be hidden.
    property var columns: [
        { key: "label", title: "Label", weight: 0, width: 28, hideable: false, shown: true, sorts: false },
        { key: "name", title: "Name", weight: 3, hideable: false, shown: true, sorts: true },
        { key: "state", title: "State", weight: 2, hideable: true, shown: true, sorts: true },
        { key: "environmentKind", title: "Kind", weight: 2, hideable: true, shown: true, sorts: true },
        { key: "isolation", title: "Isolation", weight: 2, hideable: true, shown: true, sorts: true },
        { key: "provider", title: "Provider", weight: 2, hideable: true, shown: true, sorts: true },
        { key: "template", title: "Template", weight: 2, hideable: true, shown: false, sorts: false },
        { key: "network", title: "Network", weight: 2, hideable: true, shown: false, sorts: false },
        { key: "group", title: "Group", weight: 2, hideable: true, shown: false, sorts: true }
    ]
    /// The columns a UI mode starts with (tracker #1016 section 1): Simple shows name, state and isolation; the others add kind
    /// and provider. The Columns menu still changes them until the mode changes again.
    readonly property string uiMode: controller ? controller.uiMode : "simple"
    onUiModeChanged: applyModeColumns()
    Component.onCompleted: applyModeColumns()
    function applyModeColumns() {
        const more = uiMode !== "simple"
        const next = columns.map(c => Object.assign({}, c))
        for (const c of next) if (c.key === "environmentKind" || c.key === "provider") c.shown = more
        columns = next
    }
    function shown(key) {
        // Narrow inventory retains the essential name/status and puts actual type/provider
        // under the name. The original chosen columns return on widening.
        if (narrowColumns && key !== "label" && key !== "name" && key !== "state") return false
        for (const c of columns) if (c.key === key) return c.shown
        return false
    }
    function toggleColumn(key) {
        const next = columns.map(c => Object.assign({}, c))
        for (const c of next) if (c.key === key && c.hideable) c.shown = !c.shown
        columns = next
    }
    /// The pinned host row: only when every kind is shown, nothing is grouped, searched or narrowed to a state (6.2.3).
    readonly property bool showHost: !!controller && groupBy === "none" && query.trim().length === 0
                                     && controller.filteredModel.kindFilter.length === 0 && controller.filteredModel.stateFilter.length === 0

    color: LavenderPalette.surface
    objectName: "environmentTable"
    implicitHeight: 240

    Binding { when: table.visible; target: table.controller ? table.controller.filteredModel : null; property: "query"; value: table.query }
    Binding { when: table.visible; target: table.controller ? table.controller.filteredModel : null; property: "groupBy"; value: table.groupBy }
    Binding { when: table.visible; target: table.controller ? table.controller.filteredModel : null; property: "sortBy"; value: table.sortBy }
    Binding { when: table.visible; target: table.controller ? table.controller.filteredModel : null; property: "sortDescending"; value: table.sortDescending }

    // The selection follows the environment, not the row number: a refresh that reorders keeps it, one that removes it drops it.
    function pruneSelection() {
        if (!controller) return
        const kept = selectedIds.filter(id => !!controller.model.get(id).workloadId)
        if (kept.length !== selectedIds.length) selectedIds = kept
        if (selectedId.length > 0 && !controller.model.get(selectedId).workloadId) selectedId = kept.length > 0 ? kept[kept.length - 1] : ""
    }
    Connections {
        target: table.controller ? table.controller.model : null
        function onRowsRemoved() { table.pruneSelection() }
        function onModelReset() { table.pruneSelection() }
    }

    function isSelected(id) { return selectedIds.indexOf(id) >= 0 }
    function selectOnly(id) { selectedIds = [id]; selectedId = id }
    function toggle(id) {
        if (isSelected(id)) {
            selectedIds = selectedIds.filter(x => x !== id)
            selectedId = selectedIds.length > 0 ? selectedIds[selectedIds.length - 1] : ""
        } else {
            selectedIds = selectedIds.concat([id])
            selectedId = id
        }
    }
    function idAt(row) {
        const m = controller.filteredModel
        return m.data(m.index(row, 0), 257) // WorkloadIdRole (Qt::UserRole + 1)
    }
    function selectRange(toRow) {
        const from = Math.max(0, list.currentIndex)
        const ids = []
        for (let r = Math.min(from, toRow); r <= Math.max(from, toRow); ++r) ids.push(idAt(r))
        selectedIds = ids
        selectedId = idAt(toRow)
    }
    function selectAll() {
        const ids = []
        for (let r = 0; r < list.count; ++r) ids.push(idAt(r))
        selectedIds = ids
        if (ids.length > 0 && selectedId.length === 0) selectedId = ids[0]
    }

    // One glyph set, used everywhere (6.2.3 and 6.2.5).
    function stateGlyph(state) {
        return state === "running" ? "●" : state === "paused" ? "‖" : state === "suspended" ? "☾"
             : state === "starting" || state === "stopping" ? "◐" : state === "crashed" ? "✕" : !state || state === "unknown" ? "?" : "○"
    }
    function stateTone(state) {
        return state === "running" ? LavenderPalette.ok : state === "paused" || state === "suspended" ? LavenderPalette.caution
             : state === "crashed" ? LavenderPalette.danger : LavenderPalette.textPrimary
    }
    function isolationGlyph(isolation) {
        return isolation === "separate" ? "■" : isolation === "contained" ? "◧" : isolation === "integrated" ? "⧉"
             : isolation === "administrator" ? "⚠" : "⬚"
    }
    function toggleSort(column) {
        if (table.sortBy === column) table.sortDescending = !table.sortDescending
        else { table.sortBy = column; table.sortDescending = false }
    }

    Menu {
        id: columnsMenu
        objectName: "columnsMenu"
        Repeater {
            model: table.columns.filter(c => c.hideable)
            MenuItem {
                required property var modelData
                objectName: "column_" + modelData.key
                text: modelData.title
                checkable: true
                checked: modelData.shown
                onTriggered: table.toggleColumn(modelData.key)
            }
        }
    }
    /// Opens the Columns menu (the filter bar's Columns button, or a right click on the header).
    function openColumnsMenu() { columnsMenu.popup() }

    ColumnLayout {
        anchors.fill: parent
        spacing: 0

        // Column headers: they sort, and say which column and which way. Right click chooses the columns.
        RowLayout {
            objectName: "tableHeader"
            Layout.fillWidth: true
            Layout.leftMargin: LavenderPalette.spacing
            Layout.rightMargin: LavenderPalette.spacing
            spacing: LavenderPalette.spacing
            TapHandler { acceptedButtons: Qt.RightButton; onTapped: columnsMenu.popup() }
            Repeater {
                model: table.columns
                ToolButton {
                    required property var modelData
                    objectName: "header_" + (modelData.key === "environmentKind" ? "kind" : modelData.key)
                    visible: table.shown(modelData.key)
                    enabled: modelData.sorts
                    Layout.fillWidth: modelData.weight > 0
                    Layout.preferredWidth: modelData.weight > 0 ? modelData.weight : modelData.width
                    Layout.maximumWidth: modelData.weight > 0 ? Number.POSITIVE_INFINITY : modelData.width
                    text: modelData.key === "label" ? "" : modelData.title + (table.sortBy === modelData.key ? (table.sortDescending ? "  ▾" : "  ▴") : "")
                    font.bold: table.sortBy === modelData.key
                    Accessible.name: modelData.sorts ? "Sort by " + modelData.title.toLowerCase() : modelData.title
                    // Draw the header once: KDE's native ToolButton backing may otherwise
                    // paint its text as well as this custom contentItem.
                    background: Rectangle {
                        color: parent.hovered ? LavenderPalette.lavenderSoft : LavenderPalette.surfaceRaised
                        border.width: parent.activeFocus ? 1 : 0
                        border.color: LavenderPalette.lavender
                    }
                    contentItem: Label { text: parent.text; font: parent.font; color: LavenderPalette.textPrimary; horizontalAlignment: Text.AlignLeft; elide: Text.ElideRight }
                    onClicked: table.toggleSort(modelData.key)
                }
            }
        }
        Rectangle { Layout.fillWidth: true; height: 1; color: LavenderPalette.lavenderSoft }

        // This computer: the host, so "via This computer" and device holders have a visible owner (Qube Manager's dom0 row).
        ItemDelegate {
            objectName: "hostRow"
            visible: table.showHost
            Layout.fillWidth: true
            focusPolicy: Qt.NoFocus
            Accessible.name: "This computer. Its settings are the defaults for new environments."
            onDoubleClicked: table.hostRequested()
            ToolTip.visible: hovered
            ToolTip.text: "This computer has no start or stop here. Double click for the defaults new environments get."
            contentItem: RowLayout {
                spacing: LavenderPalette.spacing
                Rectangle {
                    Layout.preferredWidth: 22
                    Layout.preferredHeight: 22
                    radius: 4
                    color: LavenderPalette.textMuted
                    Label { anchors.centerIn: parent; text: "⌂"; color: LavenderPalette.surface; font.bold: true }
                }
                Label {
                    objectName: "hostName"
                    Layout.fillWidth: true
                    Layout.preferredWidth: 3
                    text: "This computer"
                    font.bold: true
                    color: LavenderPalette.textPrimary
                }
                Label {
                    Layout.fillWidth: true
                    Layout.preferredWidth: 2
                    visible: table.shown("state")
                    text: "● Running"
                    color: LavenderPalette.ok
                }
                Label {
                    Layout.fillWidth: true
                    Layout.preferredWidth: (table.shown("environmentKind") ? 2 : 0) + (table.shown("isolation") ? 2 : 0) + (table.shown("provider") ? 2 : 0)
                                           + (table.shown("template") ? 2 : 0) + (table.shown("network") ? 2 : 0) + (table.shown("group") ? 2 : 0)
                    text: "Host"
                    color: LavenderPalette.textMuted
                }
            }
            background: Rectangle { color: parent.hovered ? LavenderPalette.lavenderSoft : "transparent" }
        }

        ListView {
            id: list
            objectName: "workloadTable"
            Layout.fillWidth: true
            Layout.fillHeight: true
            clip: true
            model: table.controller && table.visible ? table.controller.filteredModel : null
            activeFocusOnTab: true
            keyNavigationEnabled: false
            Accessible.role: Accessible.List
            Accessible.name: "Environments"

            section.property: table.groupBy === "none" ? "" : "sectionLabel"
            section.criteria: ViewSection.FullString
            section.delegate: Label {
                required property string section
                objectName: "sectionHeader"
                width: list.width
                topPadding: LavenderPalette.spacing
                leftPadding: LavenderPalette.spacing
                text: section
                color: LavenderPalette.textMuted
                font.pixelSize: LavenderPalette.fontSizeSmall
                font.bold: true
                font.capitalization: Font.AllUppercase
            }

            function move(delta, extend) {
                if (count === 0) return
                const next = Math.max(0, Math.min(count - 1, currentIndex < 0 ? 0 : currentIndex + delta))
                positionViewAtIndex(next, ListView.Contain)
                if (extend) table.selectRange(next)
                else table.selectOnly(table.idAt(next))
                currentIndex = next
            }
            Keys.onUpPressed: event => move(-1, event.modifiers & Qt.ShiftModifier)
            Keys.onDownPressed: event => move(1, event.modifiers & Qt.ShiftModifier)
            Keys.onReturnPressed: if (table.selectedId.length > 0) table.detailsRequested(table.selectedId)
            Keys.onEnterPressed: if (table.selectedId.length > 0) table.detailsRequested(table.selectedId)
            Keys.onDeletePressed: if (table.selectedId.length > 0) table.deleteRequested(table.selectedId)
            Keys.onSpacePressed: {
                if (table.selectedId.length === 0) return
                const env = table.controller.model.get(table.selectedId)
                if (env.canStart) table.controller.perform(table.selectedId, "start")
                else if (env.canResume) table.controller.perform(table.selectedId, "resume")
                else if (env.canStop) table.controller.perform(table.selectedId, "stop")
            }
            Shortcut {
                sequence: StandardKey.SelectAll
                enabled: list.activeFocus
                onActivated: table.selectAll()
            }

            delegate: ItemDelegate {
                id: row
                required property int index
                required property string workloadId
                required property string name
                required property string kindLabel
                required property string group
                required property string workloadState
                required property string stateLabel
                required property string feedback
                required property string provider
                required property string isolation
                required property string isolationLabel
                required property string environmentKindLabel

                objectName: "tableRow"
                width: list.width
                highlighted: table.isSelected(row.workloadId)
                Accessible.name: row.name + ", " + row.stateLabel + ", " + row.environmentKindLabel + ", " + row.isolationLabel + ", " + row.provider
                function pick(modifiers) {
                    if (modifiers & Qt.ControlModifier) table.toggle(row.workloadId)
                    else if (modifiers & Qt.ShiftModifier) table.selectRange(row.index)
                    else table.selectOnly(row.workloadId)
                    list.currentIndex = row.index
                    list.forceActiveFocus()
                }
                onClicked: pick(0)
                TapHandler {
                    acceptedModifiers: Qt.ControlModifier
                    onTapped: row.pick(Qt.ControlModifier)
                }
                TapHandler {
                    acceptedModifiers: Qt.ShiftModifier
                    onTapped: row.pick(Qt.ShiftModifier)
                }
                onDoubleClicked: table.detailsRequested(row.workloadId)
                TapHandler {
                    acceptedButtons: Qt.RightButton
                    onTapped: {
                        if (!table.isSelected(row.workloadId)) table.selectOnly(row.workloadId)
                        list.currentIndex = row.index
                        table.actionMenuRequested(row.workloadId)
                    }
                }

                readonly property color fg: row.highlighted ? LavenderPalette.textOnAccent : LavenderPalette.textPrimary
                readonly property color fgMuted: row.highlighted ? LavenderPalette.textOnAccent : LavenderPalette.textMuted

                contentItem: RowLayout {
                    spacing: LavenderPalette.spacing
                    // Label chip: the first letter, with the isolation glyph in the corner. No label colour from the service yet.
                    Rectangle {
                        objectName: "labelChip"
                        Layout.preferredWidth: 22
                        Layout.preferredHeight: 22
                        radius: 4
                        color: row.highlighted ? LavenderPalette.textOnAccent : LavenderPalette.lavenderSoft
                        ToolTip.visible: chipHover.hovered
                        ToolTip.text: "No label · " + row.isolationLabel
                        HoverHandler { id: chipHover }
                        Label {
                            anchors.centerIn: parent
                            text: row.name.charAt(0).toUpperCase()
                            font.bold: true
                            color: row.highlighted ? LavenderPalette.lavender : LavenderPalette.textPrimary
                        }
                        Label {
                            anchors.right: parent.right
                            anchors.bottom: parent.bottom
                            anchors.margins: -3
                            text: table.isolationGlyph(row.isolation)
                            font.pixelSize: LavenderPalette.fontSizeSmall - 1
                            color: row.highlighted ? LavenderPalette.lavender : LavenderPalette.textPrimary
                        }
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        Layout.preferredWidth: 3
                        spacing: LavenderPalette.spacing / 2
                        Label {
                            objectName: "stateDot"
                            text: table.stateGlyph(row.workloadState)
                            color: row.highlighted ? LavenderPalette.textOnAccent : table.stateTone(row.workloadState)
                            Accessible.ignored: true
                        }
                        Column {
                            Layout.fillWidth: true
                            spacing: 1
                            Label {
                                objectName: "nameLabel"
                                width: parent.width
                                text: row.name
                                textFormat: Text.PlainText
                                elide: Text.ElideRight
                                font.bold: true
                                color: row.fg
                            }
                            Label {
                                objectName: "inventoryType"
                                width: parent.width
                                visible: table.concise
                                text: row.kindLabel + (table.narrowColumns && row.provider.length > 0 ? " · " + row.provider : "")
                                textFormat: Text.PlainText
                                elide: Text.ElideRight
                                font.pixelSize: LavenderPalette.fontSizeSmall
                                color: row.fgMuted
                            }
                        }
                    }
                    Label {
                        objectName: "stateLabel"
                        visible: table.shown("state")
                        Layout.fillWidth: true
                        Layout.preferredWidth: 2
                        text: table.stateGlyph(row.workloadState) + " " + (row.feedback.length > 0 ? row.stateLabel + " · " + row.feedback : row.stateLabel)
                        elide: Text.ElideRight
                        color: row.highlighted ? LavenderPalette.textOnAccent : table.stateTone(row.workloadState)
                    }
                    Label {
                        objectName: "kindCell"
                        visible: table.shown("environmentKind")
                        Layout.fillWidth: true
                        Layout.preferredWidth: 2
                        text: row.environmentKindLabel
                        elide: Text.ElideRight
                        color: row.fgMuted
                    }
                    Label {
                        objectName: "isolationCell"
                        visible: table.shown("isolation")
                        Layout.fillWidth: true
                        Layout.preferredWidth: 2
                        text: table.isolationGlyph(row.isolation) + " " + row.isolationLabel
                        elide: Text.ElideRight
                        color: row.fgMuted
                    }
                    Label {
                        objectName: "providerCell"
                        visible: table.shown("provider")
                        Layout.fillWidth: true
                        Layout.preferredWidth: 2
                        text: row.provider
                        elide: Text.ElideRight
                        color: row.fgMuted
                    }
                    Label {
                        visible: table.shown("template")
                        Layout.fillWidth: true
                        Layout.preferredWidth: 2
                        text: "Not reported"
                        elide: Text.ElideRight
                        color: row.fgMuted
                    }
                    Label {
                        visible: table.shown("network")
                        Layout.fillWidth: true
                        Layout.preferredWidth: 2
                        text: "Not reported"
                        elide: Text.ElideRight
                        color: row.fgMuted
                    }
                    Label {
                        visible: table.shown("group")
                        Layout.fillWidth: true
                        Layout.preferredWidth: 2
                        text: row.group.length > 0 ? row.group : "—"
                        elide: Text.ElideRight
                        color: row.fgMuted
                    }
                }
                background: Rectangle {
                    color: row.highlighted ? LavenderPalette.lavender : (row.hovered ? LavenderPalette.lavenderSoft
                           : (row.index % 2 === 1 ? Qt.tint(LavenderPalette.surface, Qt.rgba(LavenderPalette.textPrimary.r, LavenderPalette.textPrimary.g, LavenderPalette.textPrimary.b, 0.035)) : LavenderPalette.surface))
                    border.width: list.activeFocus && list.currentIndex === row.index ? 1 : 0
                    border.color: LavenderPalette.textPrimary
                }
            }
        }
    }
}
