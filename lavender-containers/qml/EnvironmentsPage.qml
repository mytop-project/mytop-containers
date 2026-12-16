import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

ColumnLayout {
    id: environmentPage
    required property var manager

    ContainersView {
        allowEnrollment: true
        Layout.fillWidth: true
        Layout.fillHeight: true
        controller: environmentPage.manager
        onIsolationRequested: workloadId => { environmentPage.manager.loadIsolation(workloadId) }
    }
    ScrollView {
        Layout.fillWidth: true
        // The list keeps the rest of the page; the isolation details never take more than 30% of it.
        Layout.preferredHeight: Math.min(220, environmentPage.height * 0.3)
        visible: environmentPage.manager.isolation.type !== undefined
        clip: true
        contentWidth: availableWidth
        ScrollBar.vertical.policy: ScrollBar.AlwaysOn
        IsolationView {
            width: parent.width
            panel: environmentPage.manager.isolation
        }
    }
}
