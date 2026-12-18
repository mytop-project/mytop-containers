import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// The environments as a table, one row each: state, name, kind, group. Click selects, double click or Enter opens the
// environment's page, arrow keys move, right click opens the actions. The column headers sort. Status is a shape and a word.
Rectangle {
    id: table

    property var controller
    /// The selected workload id; empty when nothing is.
    property string selectedId: ""
    signal detailsRequested(string workloadId)
    signal actionMenuRequested(string workloadId)

    /// Narrow to what matches and keep like with like together, as the list does.
    property string query: ""
    property string groupBy: "none"
    property string sortBy: "name"
    property bool sortDescending: false
    readonly property int count: list.count

    color: LavenderPalette.surface
    objectName: "environmentTable"
    implicitHeight: 240

    Binding { when: table.visible; target: table.controller ? table.controller.filteredModel : null; property: "query"; value: table.query }
    Binding { when: table.visible; target: table.controller ? table.controller.filteredModel : null; property: "groupBy"; value: table.groupBy }
    Binding { when: table.visible; target: table.controller ? table.controller.filteredModel : null; property: "sortBy"; value: table.sortBy }
    Binding { when: table.visible; target: table.controller ? table.controller.filteredModel : null; property: "sortDescending"; value: table.sortDescending }

    // The selection follows the environment, not the row number: a refresh that reorders keeps it, one that removes it clears it.
    Connections {
        target: table.controller ? table.controller.model : null
        function onRowsRemoved() { if (table.selectedId.length > 0 && !table.controller.model.get(table.selectedId).workloadId) table.selectedId = "" }
        function onModelReset() { if (table.selectedId.length > 0 && !table.controller.model.get(table.selectedId).workloadId) table.selectedId = "" }
    }

    function stateGlyph(state) {
        return state === "running" ? "●" : state === "paused" || state === "suspended" ? "◐" : state === "crashed" ? "✕" : "○"
    }
    function stateTone(state) {
        return state === "running" ? LavenderPalette.ok : state === "paused" || state === "suspended" ? LavenderPalette.caution
             : state === "crashed" ? LavenderPalette.danger : LavenderPalette.textMuted
    }
    function toggleSort(column) {
        if (table.sortBy === column) table.sortDescending = !table.sortDescending
        else { table.sortBy = column; table.sortDescending = false }
    }

    ColumnLayout {
        anchors.fill: parent
        spacing: 0

        // Column headers: they sort, and say which column and which way.
        RowLayout {
            objectName: "tableHeader"
            Layout.fillWidth: true
            Layout.leftMargin: LavenderPalette.spacing
            Layout.rightMargin: LavenderPalette.spacing
            spacing: LavenderPalette.spacing
            Repeater {
                model: [
                    {key: "name", title: "Name", weight: 3},
                    {key: "state", title: "State", weight: 2},
                    {key: "kind", title: "Kind", weight: 2},
                    {key: "group", title: "Group", weight: 2}
                ]
                ToolButton {
                    required property var modelData
                    objectName: "header_" + modelData.key
                    Layout.fillWidth: true
                    Layout.preferredWidth: modelData.weight
                    text: modelData.title + (table.sortBy === modelData.key ? (table.sortDescending ? "  ▾" : "  ▴") : "")
                    font.bold: table.sortBy === modelData.key
                    Accessible.name: "Sort by " + modelData.title.toLowerCase()
                    contentItem: Label { text: parent.text; font: parent.font; color: LavenderPalette.textMuted; horizontalAlignment: Text.AlignLeft; elide: Text.ElideRight }
                    onClicked: table.toggleSort(modelData.key)
                }
            }
        }
        Rectangle { Layout.fillWidth: true; height: 1; color: LavenderPalette.lavenderSoft }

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

            function move(delta) {
                if (count === 0) return
                const next = Math.max(0, Math.min(count - 1, currentIndex < 0 ? 0 : currentIndex + delta))
                currentIndex = next
                positionViewAtIndex(next, ListView.Contain)
                const item = itemAtIndex(next)
                if (item) table.selectedId = item.workloadId
            }
            Keys.onUpPressed: move(-1)
            Keys.onDownPressed: move(1)
            Keys.onReturnPressed: if (table.selectedId.length > 0) table.detailsRequested(table.selectedId)
            Keys.onEnterPressed: if (table.selectedId.length > 0) table.detailsRequested(table.selectedId)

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

                objectName: "tableRow"
                width: list.width
                highlighted: table.selectedId === row.workloadId
                Accessible.name: row.name + ", " + row.stateLabel + ", " + row.kindLabel
                onClicked: { table.selectedId = row.workloadId; list.currentIndex = row.index; list.forceActiveFocus() }
                onDoubleClicked: table.detailsRequested(row.workloadId)
                TapHandler { acceptedButtons: Qt.RightButton; onTapped: { table.selectedId = row.workloadId; list.currentIndex = row.index; table.actionMenuRequested(row.workloadId) } }

                contentItem: RowLayout {
                    spacing: LavenderPalette.spacing
                    RowLayout {
                        Layout.fillWidth: true
                        Layout.preferredWidth: 3
                        spacing: LavenderPalette.spacing / 2
                        Label {
                            objectName: "stateDot"
                            text: table.stateGlyph(row.workloadState)
                            color: table.stateTone(row.workloadState)
                            Accessible.ignored: true
                        }
                        Label {
                            objectName: "nameLabel"
                            Layout.fillWidth: true
                            text: row.name
                            textFormat: Text.PlainText
                            elide: Text.ElideRight
                            font.bold: true
                            color: row.highlighted ? LavenderPalette.textOnAccent : LavenderPalette.textPrimary
                        }
                    }
                    Label {
                        objectName: "stateLabel"
                        Layout.fillWidth: true
                        Layout.preferredWidth: 2
                        text: row.feedback.length > 0 ? row.stateLabel + " · " + row.feedback : row.stateLabel
                        elide: Text.ElideRight
                        color: row.highlighted ? LavenderPalette.textOnAccent : table.stateTone(row.workloadState)
                    }
                    Label {
                        Layout.fillWidth: true
                        Layout.preferredWidth: 2
                        text: row.kindLabel
                        elide: Text.ElideRight
                        color: row.highlighted ? LavenderPalette.textOnAccent : LavenderPalette.textMuted
                    }
                    Label {
                        Layout.fillWidth: true
                        Layout.preferredWidth: 2
                        text: row.group.length > 0 ? row.group : "—"
                        elide: Text.ElideRight
                        color: row.highlighted ? LavenderPalette.textOnAccent : LavenderPalette.textMuted
                    }
                }
                background: Rectangle {
                    color: row.highlighted ? LavenderPalette.lavender : (row.hovered ? LavenderPalette.lavenderSoft : "transparent")
                }
            }
        }
    }
}
