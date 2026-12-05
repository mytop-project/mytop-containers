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

    // "What it can reach", one plain line per kind (wording from OniiDroid's ContainerReach), generated only from what the
    // daemon reported, so it cannot say more than the isolation list. A kind the daemon did not report says so.
    readonly property var reachLines: {
        if (!available) return []
        const has = {}
        for (const item of panel.residual) has[item.authority] = true
        // An integrated container's sharing is read from its own configuration, so what is absent really is absent.
        const readable = panel.kind === "INTEGRATED_CONTAINER" && !has.HOST_INTEGRATION_UNVERIFIED
        const unknown = "Not reported by the daemon"
        const lines = []
        lines.push({ kind: "Files", what: has.SHARED_HOME_DIRECTORY ? "Your home folder" + (has.HOST_FILESYSTEM_PASSTHROUGH ? ", and other host folders" : "")
                    : has.HOST_FILESYSTEM_PASSTHROUGH ? "Host folders passed through" : readable ? "Its own files only" : unknown })
        lines.push({ kind: "Screen", what: has.SHARED_DISPLAY_SOCKET ? "Shows its windows on the desktop" : readable ? "No windows on the desktop" : unknown })
        lines.push({ kind: "Sound", what: has.SHARED_AUDIO_SOCKET ? "Plays sound" : readable ? "No sound" : unknown })
        lines.push({ kind: "Devices", what: has.HOST_GPU_DRI || has.HOST_GPU_NVIDIA || has.HOST_DEVICE_NODES
                    ? [has.HOST_GPU_DRI || has.HOST_GPU_NVIDIA ? "The graphics card" : "", has.HOST_DEVICE_NODES ? "host device files" : ""].filter(t => t.length > 0).join(" and ")
                    : readable ? "None" : unknown })
        lines.push({ kind: "Network", what: has.HOST_NAMESPACES ? "This computer's own network and other host namespaces"
                    : readable ? "Its own network, kept apart from this computer's" : unknown })
        return lines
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
                color: modelData.verdict === "PROVEN" ? LavenderPalette.ok : LavenderPalette.textMuted
                text: view.words(modelData.guarantee) + ": " + (modelData.verdict === "PROVEN" ? "proven" : "not proven")
                      + (modelData.required ? " (required)" : "") + ". " + modelData.evidence + "."
            }
        }
        Label {
            visible: view.available && view.panel.residual.length > 0
            text: "What this workload can still reach"
            color: LavenderPalette.textPrimary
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
            visible: view.available
            text: "What it can reach"
            color: LavenderPalette.textPrimary
            font.bold: true
        }
        Repeater {
            model: view.reachLines
            Label {
                required property var modelData
                objectName: "reachLine"
                width: column.width
                wrapMode: Text.Wrap
                color: LavenderPalette.textMuted
                text: modelData.kind + ": " + modelData.what
            }
        }
        Label {
            objectName: "noteLabel"
            visible: view.available
            width: parent.width
            wrapMode: Text.Wrap
            color: LavenderPalette.textMuted
            font.pixelSize: LavenderPalette.fontSizeSmall
            text: view.available ? view.panel.note : ""
        }
    }
}
