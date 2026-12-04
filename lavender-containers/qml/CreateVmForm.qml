import QtQuick
import QtQuick.Controls

// A separate computer. Each choice maps to a VmSpec field; the daemon checks the host before anything is created.
Rectangle {
    id: form

    property var controller
    property string submitText: "Create"
    property bool busy: false
    readonly property bool windows: guestBox.currentIndex === 1
    readonly property var spec: {
        const disks = [{
            path: form.controller ? form.controller.defaultDiskPath(nameField.text) : "",
            format: "QCOW2",
            bus: form.windows ? "SATA" : "VIRTIO",
            createSizeGiB: parseInt(diskField.text) || 0
        }]
        if (mediaField.text.length > 0) disks.push({ path: mediaField.text, cdrom: true, readOnly: true, bus: "SATA" })
        return {
            name: nameField.text,
            guest: form.windows ? "WINDOWS_11" : "LINUX",
            arch: ["X86_64", "AARCH64", "RISCV64", "PPC64LE", "S390X"][archBox.currentIndex],
            cpus: parseInt(cpusField.text) || 0,
            memoryMiB: parseInt(memoryField.text) || 0,
            acceleration: accelBox.currentIndex === 0 ? "KVM" : "TCG",
            firmware: "UEFI",
            tpm: form.windows,
            disks: disks
        }
    }
    readonly property bool valid: nameField.text.length > 0 && spec.cpus > 0 && spec.memoryMiB > 0 && spec.disks[0].createSizeGiB > 0
    signal submitted(var spec)

    implicitWidth: 360
    implicitHeight: column.implicitHeight + 2 * LavenderPalette.spacing
    color: LavenderPalette.surface

    Column {
        id: column
        anchors.fill: parent
        anchors.margins: LavenderPalette.spacing
        spacing: LavenderPalette.spacing

        TextField { id: nameField; objectName: "vmNameField"; width: parent.width; placeholderText: "Name" }
        ComboBox { id: guestBox; objectName: "guestBox"; width: parent.width; model: ["Linux", "Windows 11 (UEFI and a software TPM)"] }
        ComboBox { id: archBox; objectName: "archBox"; width: parent.width; model: ["x86-64", "ARM 64", "RISC-V 64", "PowerPC 64 LE", "IBM Z"] }
        ComboBox { id: accelBox; objectName: "accelBox"; width: parent.width; model: ["Hardware acceleration (KVM)", "Emulation (slow; any architecture)"] }
        TextField { id: cpusField; objectName: "vmCpusField"; width: parent.width; placeholderText: "Virtual CPUs"; text: "2"; validator: IntValidator { bottom: 1; top: 256 } }
        TextField { id: memoryField; objectName: "vmMemoryField"; width: parent.width; placeholderText: "Memory in MiB"; text: "4096"; validator: IntValidator { bottom: 64; top: 4194304 } }
        TextField { id: diskField; objectName: "vmDiskField"; width: parent.width; placeholderText: "New disk size in GiB"; text: "32"; validator: IntValidator { bottom: 1; top: 65536 } }
        TextField { id: mediaField; objectName: "vmMediaField"; width: parent.width; placeholderText: "Installer image (ISO), optional" }
        Label {
            objectName: "vmNoteLabel"
            width: parent.width
            wrapMode: Text.Wrap
            color: LavenderPalette.textMuted
            text: "The disk is created under your data folder and is never deleted by this page. The VM is defined, then enrolled, then listed; each result is shown separately."
        }
        Label {
            objectName: "vmProblemLabel"
            width: parent.width
            wrapMode: Text.Wrap
            visible: !!form.controller && form.controller.validation.ok === false
            color: LavenderPalette.danger
            text: form.controller && form.controller.validation.problems ? form.controller.validation.problems.join(" ") : ""
        }
        Button {
            objectName: "vmCreateButton"
            text: form.submitText
            enabled: form.valid && !form.busy
            onClicked: form.submitted(form.spec)
        }
    }
}
