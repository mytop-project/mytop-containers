import QtQuick
import QtQuick.Layouts
import org.kde.kcmutils as KCM
import Lavender.Containers 1.0

// The settings module. Not run in CI (needs the KDE frameworks); see lavender-containers/README.md.
KCM.SimpleKCM {
    id: page

    ContainersController {
        id: containers
        Component.onCompleted: startPolling()
    }

    ColumnLayout {
        ContainersView {
            Layout.fillWidth: true
            Layout.preferredHeight: 320
            controller: containers
            onIsolationRequested: workloadId => { containers.loadIsolation(workloadId) }
        }
        IsolationView {
            Layout.fillWidth: true
            visible: containers.isolation.type !== undefined
            panel: containers.isolation
        }
        CreationStatus {
            Layout.fillWidth: true
            controller: containers
        }
        CreateVmForm {
            Layout.fillWidth: true
            controller: containers
            busy: containers.creating
            // Validates, defines, enrolls and refreshes the daemon's list, reporting each step.
            onSubmitted: spec => containers.createVm(spec.name, JSON.stringify(spec))
        }
        CreateContainerForm {
            Layout.fillWidth: true
            controller: containers
            busy: containers.creating
            // Validates with the daemon, then runs its own integrated-create; the outcome shows in the list's result line.
            onSubmitted: spec => containers.createContainer(spec.name, JSON.stringify(spec))
        }
    }
}
