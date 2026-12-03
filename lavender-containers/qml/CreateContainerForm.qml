import QtQuick
import QtQuick.Controls

// A distrobox-style container, described by what it shares. Each choice is what the daemon later reports as residual authority.
Rectangle {
    id: form

    property var controller
    property string submitText: "Create"
    /// The IntegratedSpec the daemon reads, as a plain object.
    readonly property var spec: ({
        name: nameField.text,
        image: imageField.text,
        pull: pullCheck.checked ? "MISSING" : "NEVER",
        home: ["NONE", "READ_ONLY", "READ_WRITE"][homeBox.currentIndex],
        display: displayCheck.checked,
        audio: audioCheck.checked,
        gpu: ["NONE", "DRI", "NVIDIA_CDI", "DRI_AND_NVIDIA_CDI"][gpuBox.currentIndex],
        network: ["DEFAULT", "HOST", "NONE"][networkBox.currentIndex]
    })
    readonly property var sharing: {
        const items = []
        if (homeBox.currentIndex > 0) items.push(homeBox.currentIndex === 1 ? "your home folder (read only)" : "your home folder (read and write)")
        if (displayCheck.checked) items.push("your display")
        if (audioCheck.checked) items.push("your audio")
        if (gpuBox.currentIndex > 0) items.push("the GPU")
        if (networkBox.currentIndex === 1) items.push("the host network")
        return items
    }
    readonly property bool valid: nameField.text.length > 0 && imageField.text.length > 0
    signal submitted(var spec)

    implicitWidth: 360
    implicitHeight: column.implicitHeight + 2 * LavenderPalette.spacing
    color: LavenderPalette.surface

    Column {
        id: column
        anchors.fill: parent
        anchors.margins: LavenderPalette.spacing
        spacing: LavenderPalette.spacing

        TextField { id: nameField; objectName: "nameField"; width: parent.width; placeholderText: "Name" }
        TextField { id: imageField; objectName: "imageField"; width: parent.width; placeholderText: "Image, such as registry.fedoraproject.org/fedora-toolbox:latest" }
        CheckBox { id: pullCheck; objectName: "pullCheck"; text: "Download the image if it is missing" }
        ComboBox { id: homeBox; objectName: "homeBox"; width: parent.width; model: ["Do not share my home folder", "Share my home folder (read only)", "Share my home folder (read and write)"] }
        ComboBox { id: gpuBox; objectName: "gpuBox"; width: parent.width; model: ["No GPU", "GPU (render nodes)", "NVIDIA GPU (CDI)", "GPU and NVIDIA (CDI)"] }
        ComboBox { id: networkBox; objectName: "networkBox"; width: parent.width; model: ["Own network (default)", "Host network", "No network"] }
        CheckBox { id: displayCheck; objectName: "displayCheck"; text: "Show windows on my display" }
        CheckBox { id: audioCheck; objectName: "audioCheck"; text: "Play sound" }
        Label {
            objectName: "sharingLabel"
            width: parent.width
            wrapMode: Text.Wrap
            color: form.sharing.length > 0 ? LavenderPalette.caution : LavenderPalette.onSurfaceMuted
            text: form.sharing.length > 0 ? "This container will share: " + form.sharing.join(", ") + "." : "This container shares nothing you did not choose."
        }
        Label {
            objectName: "problemLabel"
            width: parent.width
            wrapMode: Text.Wrap
            visible: !!form.controller && form.controller.validation.ok === false
            color: LavenderPalette.danger
            text: form.controller && form.controller.validation.problems ? form.controller.validation.problems.join(" ") : ""
        }
        Button {
            objectName: "createButton"
            text: form.submitText
            enabled: form.valid
            onClicked: form.submitted(form.spec)
        }
    }
}
