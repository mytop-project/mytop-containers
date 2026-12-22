import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// The Activity page (tracker #1008 6.10). The service keeps no audit log yet, so the Audit tab shows what was asked from this
// window and what came of it, newest first, and says that it covers this window only. Jobs follow once the service has jobs.
Rectangle {
    id: page
    required property var manager
    signal environmentRequested(string id)

    color: LavenderPalette.surface
    objectName: "activityPage"

    property var entries: manager.activity()
    Connections {
        target: page.manager
        function onActivityChanged() { page.entries = page.manager.activity() }
    }

    ColumnLayout {
        anchors.fill: parent
        anchors.margins: LavenderPalette.spacing
        spacing: LavenderPalette.spacing

        TabBar {
            id: tabs
            Layout.fillWidth: true
            TabButton { objectName: "auditTab"; text: "Audit" }
            TabButton { objectName: "jobsTab"; text: "Jobs" }
        }
        StackLayout {
            Layout.fillWidth: true
            Layout.fillHeight: true
            currentIndex: tabs.currentIndex

            ColumnLayout {
                spacing: LavenderPalette.spacing
                Label {
                    objectName: "auditScope"
                    Layout.fillWidth: true
                    wrapMode: Text.Wrap
                    color: LavenderPalette.textMuted
                    text: "The environment service does not keep an audit log yet. This list shows what was asked from this window since it opened."
                }
                Label {
                    objectName: "activityEmpty"
                    visible: page.entries.length === 0
                    Layout.fillWidth: true
                    wrapMode: Text.Wrap
                    color: LavenderPalette.textMuted
                    text: "No activity yet"
                }
                ListView {
                    id: list
                    objectName: "activityList"
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    clip: true
                    activeFocusOnTab: true
                    model: page.entries
                    delegate: ItemDelegate {
                        required property var modelData
                        objectName: "activityRow"
                        width: ListView.view.width
                        focusPolicy: Qt.NoFocus
                        Accessible.name: modelData.time + ", " + modelData.name + ", " + (modelData.isError ? "failed: " : "") + modelData.text
                        onClicked: page.environmentRequested(modelData.workloadId)
                        contentItem: RowLayout {
                            spacing: LavenderPalette.spacing
                            Label {
                                text: modelData.time
                                color: LavenderPalette.textMuted
                                font.pixelSize: LavenderPalette.fontSizeSmall
                            }
                            Label {
                                text: modelData.isError ? "\u2715 Failed" : "\u2713 Done"
                                color: modelData.isError ? LavenderPalette.danger : LavenderPalette.ok
                                font.pixelSize: LavenderPalette.fontSizeSmall
                            }
                            Label {
                                text: modelData.name
                                color: LavenderPalette.textPrimary
                                font.bold: true
                            }
                            Label {
                                Layout.fillWidth: true
                                elide: Text.ElideRight
                                text: modelData.text
                                color: LavenderPalette.textPrimary
                            }
                        }
                    }
                }
            }

            ColumnLayout {
                Label {
                    objectName: "jobsNotice"
                    Layout.fillWidth: true
                    wrapMode: Text.Wrap
                    color: LavenderPalette.textMuted
                    text: page.manager.creating ? "Creating " + (page.manager.creation.name || "an environment") + "\u2026 The environment service does not list its jobs yet, so only builds started from this window show here."
                                                : "No jobs running. The environment service does not list its jobs yet, so only builds started from this window show here."
                }
                Item { Layout.fillHeight: true }
            }
        }
    }
}
