import QtQuick
import QtQuick.Controls

// The three outcomes of making a VM, separately: defined, enrolled, in the daemon's list. The UUID is shown as soon as it exists.
Rectangle {
    id: status

    property var controller
    readonly property var creation: controller ? controller.creation : ({})
    readonly property bool active: creation !== undefined && creation.define !== undefined

    function word(value) {
        return value === "ok" ? "done" : value === "pending" ? "not yet" : value === "refused" ? "refused"
             : value === "failed" ? "failed" : value === "rejected" ? "rejected by the daemon"
             : value === "missing" ? "not listed" : value === "error" ? "could not be checked" : String(value)
    }

    visible: active
    implicitWidth: 360
    implicitHeight: column.implicitHeight + 2 * LavenderPalette.spacing
    color: LavenderPalette.surfaceRaised
    radius: LavenderPalette.radius

    Column {
        id: column
        anchors.fill: parent
        anchors.margins: LavenderPalette.spacing
        spacing: LavenderPalette.spacing / 2

        Label { objectName: "creationName"; text: status.active ? status.creation.name : ""; color: LavenderPalette.textPrimary; font.bold: true }
        Label { objectName: "defineLabel"; text: "Defined: " + (status.active ? status.word(status.creation.define) : ""); color: LavenderPalette.textMuted }
        Label { objectName: "enrollLabel"; text: "Enrolled: " + (status.active ? status.word(status.creation.enroll) : ""); color: LavenderPalette.textMuted }
        Label { objectName: "inventoryLabel"; text: "In the daemon's list: " + (status.active ? status.word(status.creation.inventory) : ""); color: LavenderPalette.textMuted }
        Label {
            objectName: "uuidLabel"
            visible: status.active && status.creation.uuid.length > 0
            width: parent.width
            wrapMode: Text.WrapAnywhere
            text: "VM ID: " + (status.active ? status.creation.uuid : "")
            color: LavenderPalette.textPrimary
        }
        Button {
            objectName: "retryButton"
            visible: status.active && status.creation.retryable === true
            enabled: !!status.controller && !status.controller.creating
            text: "Retry the unfinished steps"
            onClicked: status.controller.retryEnrollment()
        }
    }
}
