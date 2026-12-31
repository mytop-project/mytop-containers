import QtQuick
import QtQuick.Controls
import com.oniimediaworks.rainbow.ui as RUi

// A distrobox-style container, described by what it shares. Each choice is what the daemon later reports as residual authority.
Rectangle {
    id: form

    property var controller
    property string submitText: "Create"
    /// The IntegratedSpec the daemon reads, as a plain object.
    property bool busy: false
    /// The Flickable the form sits in, so the wheel over a combo scrolls it.
    property Flickable scroller
    readonly property var folders: foldersArea.text.split("\n").map(line => line.trim()).filter(line => line.length > 0)
    readonly property var limits: {
        const limits = {}
        if (memoryField.text.length > 0) limits.memoryMiB = parseInt(memoryField.text)
        if (cpusField.text.length > 0) limits.cpus = parseFloat(cpusField.text)
        return limits
    }
    readonly property var spec: ({
        name: nameField.text,
        image: imageField.text,
        limits: limits,
        folders: folders.map(path => ({ hostPath: path, containerPath: path, readOnly: !writableCheck.checked })),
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
        for (const path of folders) items.push(path + (writableCheck.checked ? " (read and write)" : " (read only)"))
        return items
    }
    readonly property bool valid: nameField.text.length > 0 && imageField.text.length > 0
    signal submitted(var spec)

    // The Create stepper fills this form in step by step and reads its spec, so the spec and its rules stay in one place.
    property alias nameText: nameField.text
    property alias imageText: imageField.text
    property alias pullChecked: pullCheck.checked
    property alias homeIndex: homeBox.currentIndex
    property alias networkIndex: networkBox.currentIndex
    property alias memoryText: memoryField.text
    property alias cpusText: cpusField.text
    property alias foldersText: foldersArea.text
    property alias writableChecked: writableCheck.checked
    property alias displayChecked: displayCheck.checked
    property alias audioChecked: audioCheck.checked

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
        RUi.CheckBox { id: pullCheck; objectName: "pullCheck"; text: "Download the image if it is missing" }
        RUi.ComboBox { scroller: form.scroller; id: homeBox; objectName: "homeBox"; width: parent.width; model: ["Do not share my home folder", "Share my home folder (read only)", "Share my home folder (read and write)"] }
        RUi.ComboBox { scroller: form.scroller; id: gpuBox; objectName: "gpuBox"; width: parent.width; model: ["No GPU", "GPU (render nodes)", "NVIDIA GPU (CDI)", "GPU and NVIDIA (CDI)"] }
        RUi.ComboBox { scroller: form.scroller; id: networkBox; objectName: "networkBox"; width: parent.width; model: ["Own network (default)", "Host network", "No network"] }
        TextField { id: memoryField; objectName: "memoryField"; width: parent.width; placeholderText: "Memory limit in MiB (optional)"; validator: IntValidator { bottom: 16; top: 4194304 } }
        TextField { id: cpusField; objectName: "cpusField"; width: parent.width; placeholderText: "CPU limit, such as 2 or 0.5 (optional)"; validator: DoubleValidator { bottom: 0.1; top: 1024; decimals: 2 } }
        TextArea { id: foldersArea; objectName: "foldersArea"; width: parent.width; placeholderText: "Folders to share, one absolute path per line"; implicitHeight: 64 }
        RUi.CheckBox { id: writableCheck; objectName: "writableCheck"; text: "Let the container change files in those folders" }
        RUi.CheckBox { id: displayCheck; objectName: "displayCheck"; text: "Show windows on my display" }
        RUi.CheckBox { id: audioCheck; objectName: "audioCheck"; text: "Play sound" }
        Label {
            objectName: "sharingLabel"
            width: parent.width
            wrapMode: Text.Wrap
            color: form.sharing.length > 0 ? LavenderPalette.caution : LavenderPalette.textMuted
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
            enabled: form.valid && !form.busy
            onClicked: form.submitted(form.spec)
        }
    }
}
