import QtQuick
import QtQuick.Controls
import Lavender.Containers 1.0

// The standalone Environment Manager window. The command line (`--page`, `--environment`, `--section`, `--create`) arrives
// as the start* properties; the window's size is restored and saved by the program.
ApplicationWindow {
    id: window
    visible: true
    title: "Environments"
    width: 1180
    height: 760
    minimumWidth: 360
    minimumHeight: 480

    property string startPage: "environments"
    property string startEnvironment: ""
    property string startSection: ""
    property bool startCreate: false

    ContainersController {
        id: containers
        Component.onCompleted: startPolling()
    }

    ManagerWindow {
        objectName: "managerFrame"
        anchors.fill: parent
        manager: containers
        currentPage: window.startPage
        startEnvironment: window.startEnvironment
        startSection: window.startSection
        startCreate: window.startCreate
    }
}
