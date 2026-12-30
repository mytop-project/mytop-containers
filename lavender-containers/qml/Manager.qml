import QtQuick
import QtQuick.Controls
import Lavender.Containers 1.0

// The standalone Environment Manager window. The command line (`--page`, `--environment`, `--section`, `--create`) arrives
// as the start* properties; the window's size is restored and saved by the program.
ApplicationWindow {
    id: window
    visible: true
    title: "Rainbow Environment Manager"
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

    /// A second launch handed its arguments over (6.1.4): show what it asked for in this window and bring it forward.
    function handoff(page, environment, section, create) {
        frame.startEnvironment = environment
        frame.startSection = section
        frame.startCreate = create
        if (page.length > 0) frame.showPage(page)
        frame.apply()
        window.show()
        window.raise()
        window.requestActivate()
    }

    ManagerWindow {
        id: frame
        objectName: "managerFrame"
        anchors.fill: parent
        manager: containers
        currentPage: window.startPage
        startEnvironment: window.startEnvironment
        startSection: window.startSection
        startCreate: window.startCreate
    }
}
