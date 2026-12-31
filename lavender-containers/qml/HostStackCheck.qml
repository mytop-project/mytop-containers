import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import com.oniimediaworks.rainbow.ui as RUi

// A read-only view of the actual host checks. Optional components never block the chosen configuration.
ColumnLayout {
    id: root
    required property var manager
    required property var plan
    property string requestedFamily: ""
    property bool seed: false
    property bool shown: true
    property bool expanded: false
    property bool full: false
    readonly property string family: plan.family || requestedFamily
    readonly property var result: {
        manager.capabilities
        manager.providers
        return manager.stackReadiness(plan, requestedFamily, full, seed)
    }
    visible: shown && family.length > 0
    spacing: LavenderPalette.spacing

    RowLayout {
        Layout.fillWidth: true
        Label {
            Layout.fillWidth: true
            wrapMode: Text.WordWrap
            font.bold: true
            color: root.result.blocking > 0 ? LavenderPalette.caution : LavenderPalette.textPrimary
            text: !root.result.loaded ? "Checking host setup…"
                  : root.result.blocking > 0 ? "Host setup · " + root.result.blocking + " required checks need attention"
                  : "Host setup · required checks ready"
        }
        Button {
            objectName: "expandHostStack"
            text: root.expanded ? "Hide checks" : "Review checks"
            flat: true
            onClicked: root.expanded = !root.expanded
        }
    }
    RUi.CheckBox {
        visible: root.expanded
        objectName: "showFullStack"
        text: "Show optional components for the full stack"
        checked: root.full
        onToggled: root.full = checked
    }
    Repeater {
        model: root.expanded ? (root.result.rows || []) : []
        ColumnLayout {
            required property var modelData
            objectName: "stackRow_" + modelData.id
            Layout.fillWidth: true
            spacing: 1
            Label {
                Layout.fillWidth: true
                wrapMode: Text.WordWrap
                font.bold: true
                color: modelData.available ? LavenderPalette.ok : (modelData.required ? LavenderPalette.caution : LavenderPalette.textMuted)
                text: (modelData.available ? "✓ " : "○ ") + modelData.label + (modelData.required ? "" : " (optional)")
                      + (modelData.status === "UNKNOWN" ? " · not verified" : "")
            }
            Label {
                Layout.fillWidth: true
                visible: text.length > 0
                wrapMode: Text.WordWrap
                color: LavenderPalette.textMuted
                text: [modelData.detail, modelData.note].filter(s => !!s).join(" · ")
            }
        }
    }
    Label {
        visible: root.expanded && !!root.result.command
        Layout.fillWidth: true
        wrapMode: Text.WordWrap
        color: LavenderPalette.textMuted
        text: "Suggested host packages. Review and run this yourself, then refresh the checks."
    }
    TextArea {
        visible: root.expanded && !!root.result.command
        Layout.fillWidth: true
        readOnly: true
        selectByMouse: true
        wrapMode: TextEdit.WrapAnywhere
        text: root.result.command || ""
    }
    Label {
        visible: root.expanded && root.result.restart === true
        Layout.fillWidth: true
        wrapMode: Text.WordWrap
        color: LavenderPalette.textMuted
        text: "This image-based host needs a reboot after layering packages."
    }
    RowLayout {
        visible: root.expanded
        Button {
            visible: !!root.result.command
            text: "Copy command"
            onClicked: { clip.text = root.result.command; clip.selectAll(); clip.copy() }
        }
        Button {
            text: "Refresh checks"
            onClicked: { root.manager.loadCapabilities(); root.manager.loadProviders() }
        }
    }
    TextEdit { id: clip; visible: false }
}
