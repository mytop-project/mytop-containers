import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import org.kde.kcmutils as KCM
import Lavender.Containers 1.0

// The settings module: a list, and a tab for each kind of new workload, so the Create button of a long form is never
// scrolled out of reach. Embedded in the plugin as :/kcm/kcm_lavender_containers/main.qml. Not run in CI (needs the KDE
// frameworks); see lavender-containers/README.md.
KCM.AbstractKCM {
    id: page

    ContainersController {
        id: containers
        Component.onCompleted: startPolling()
    }

    ColumnLayout {
        anchors.fill: parent
        spacing: 0

        TabBar {
            id: tabs
            Layout.fillWidth: true
            TabButton { text: "Environments" }
            TabButton { text: "New container" }
            TabButton { text: "New virtual machine" }
        }

        StackLayout {
            Layout.fillWidth: true
            Layout.fillHeight: true
            currentIndex: tabs.currentIndex

            ColumnLayout {
                ContainersView {
                    allowEnrollment: true
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    controller: containers
                    onIsolationRequested: workloadId => { containers.loadIsolation(workloadId) }
                }
                ScrollView {
                    Layout.fillWidth: true
                    // The list keeps the rest of the page; the isolation details never take more than 30% of it.
                    Layout.preferredHeight: Math.min(220, page.height * 0.3)
                    visible: containers.isolation.type !== undefined
                    clip: true
                    contentWidth: availableWidth
                    ScrollBar.vertical.policy: ScrollBar.AlwaysOn
                    IsolationView {
                        width: parent.width
                        panel: containers.isolation
                    }
                }
            }

            ScrollView {
                id: containerScroll
                clip: true
                contentWidth: availableWidth
                ScrollBar.vertical.policy: ScrollBar.AlwaysOn
                CreateContainerForm {
                    width: containerScroll.availableWidth
                    controller: containers
                    scroller: containerScroll.contentItem
                    busy: containers.creating
                    // Validates with the daemon, then runs its own integrated-create; the outcome shows below.
                    onSubmitted: spec => containers.createContainer(spec.name, JSON.stringify(spec))
                }
            }

            ColumnLayout {
                CreationStatus {
                    Layout.fillWidth: true
                    controller: containers
                }
                CreateVmForm {
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    controller: containers
                    busy: containers.creating
                    // Validates, defines, enrolls and refreshes the daemon's list, reporting each step.
                    onSubmitted: spec => containers.createVm(spec.name, JSON.stringify(spec))
                }
            }
        }

        Label {
            Layout.fillWidth: true
            visible: tabs.currentIndex !== 0 && containers.lastResult.length > 0
            wrapMode: Text.Wrap
            color: containers.lastResultIsError ? LavenderPalette.danger : LavenderPalette.textMuted
            text: containers.lastResult
        }
    }
}
