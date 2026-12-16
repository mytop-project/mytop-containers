import QtQuick
import QtQuick.Controls
import Lavender.Containers 1.0

ApplicationWindow {
    visible: true
    title: Qt.application.displayName
    width: 760
    height: 560
    minimumWidth: 380
    minimumHeight: 360

    ContainersController {
        id: containers
        Component.onCompleted: startPolling()
    }

    EnvironmentsPage {
        anchors.fill: parent
        manager: containers
    }
}
