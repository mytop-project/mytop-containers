import QtQuick
import QtQuick.Controls

// Shows exactly what the daemon's isolation panel says. It never adds a claim; "not proven" is not "unsafe".
Rectangle {
    id: view

    /// The `desktop-isolation` reply: {type: "panel", claims, residual, note, ...} or {type: "unavailable", reason}.
    property var panel: ({})
    readonly property bool available: panel && panel.type === "panel"

    function words(name) {
        const text = String(name).toLowerCase().split("_").join(" ")
        return text.charAt(0).toUpperCase() + text.slice(1)
    }

    implicitWidth: 360
    implicitHeight: column.implicitHeight + 2 * LavenderPalette.spacing
    color: LavenderPalette.surface

    Column {
        id: column
        anchors.fill: parent
        anchors.margins: LavenderPalette.spacing
        spacing: LavenderPalette.spacing / 2

        Label {
            objectName: "unavailableLabel"
            visible: !view.available
            width: parent.width
            wrapMode: Text.Wrap
            color: LavenderPalette.caution
            text: view.panel && view.panel.reason ? view.panel.reason : "No isolation information is available."
        }
        Repeater {
            model: view.available ? view.panel.claims : []
            Label {
                required property var modelData
                objectName: "claimLabel"
                width: column.width
                wrapMode: Text.Wrap
                color: modelData.verdict === "PROVEN" ? LavenderPalette.ok : LavenderPalette.onSurfaceMuted
                text: view.words(modelData.guarantee) + ": " + (modelData.verdict === "PROVEN" ? "proven" : "not proven")
                      + (modelData.required ? " (required)" : "") + ". " + modelData.evidence + "."
            }
        }
        Label {
            visible: view.available && view.panel.residual.length > 0
            text: "What this workload can still reach"
            color: LavenderPalette.onSurface
            font.bold: true
        }
        Repeater {
            model: view.available ? view.panel.residual : []
            Label {
                required property var modelData
                objectName: "residualLabel"
                width: column.width
                wrapMode: Text.Wrap
                color: LavenderPalette.caution
                text: modelData.text + (modelData.planned ? " (planned for the next start)" : "")
            }
        }
        Label {
            objectName: "noteLabel"
            visible: view.available
            width: parent.width
            wrapMode: Text.Wrap
            color: LavenderPalette.onSurfaceMuted
            font.pixelSize: LavenderPalette.fontSizeSmall
            text: view.available ? view.panel.note : ""
        }
    }
}
