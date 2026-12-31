import QtQuick
import QtQuick.Controls
import com.oniimediaworks.rainbow.ui as RUi

// A separate computer. Every choice maps to a VmSpec field. Choices the host probe says are unavailable are disabled or refused
// here, before anything is submitted, with the probe's own words as evidence.
Rectangle {
    id: form

    property var controller
    property string submitText: "Create"
    property bool busy: false

    readonly property var caps: controller ? controller.capabilities : ({})
    readonly property bool capsLoaded: caps.loaded === true
    readonly property bool windows: guestBox.currentIndex === 1
    readonly property string archCode: ["x86_64", "aarch64", "riscv64", "ppc64le", "s390x"][archBox.currentIndex]
    readonly property var archInfo: capsLoaded && caps.arches ? caps.arches[archCode] : undefined
    readonly property bool emulated: accelBox.currentIndex === 1
    readonly property int firmwareIndex: firmwareBox.currentIndex
    readonly property var bridges: capsLoaded && caps.bridges ? caps.bridges : []

    function hostCap(name) {
        const entry = capsLoaded && caps.host ? caps.host[name] : undefined
        return entry ? entry : { status: "UNKNOWN", detail: "not probed" }
    }
    function hostUsable(name) { return hostCap(name).status === "AVAILABLE" }
    function bridgeAllowed(name) { return bridges.indexOf(name) >= 0 || (bridges.indexOf("all") >= 0 && bridges.indexOf("!" + name) < 0) }

    // libvirt's own answer for the chosen architecture (domain capabilities), when it gave one. When it did not, the host probes decide.
    readonly property bool known: !!archInfo && archInfo.domainCapabilitiesKnown === true
    function has(list, value) { return !known || (archInfo[list] || []).indexOf(value) >= 0 }
    readonly property bool uefiOffered: known ? (archInfo.firmwareAutoselect === true || (archInfo.firmwareLoaders || []).length > 0)
                                              : (archCode !== "x86_64" || hostUsable("OVMF_UEFI"))
    readonly property string notHere: " (not available on this computer)"
    readonly property var firmwareChoices: [
        { base: "BIOS", text: "BIOS", enabled: true },
        { base: "UEFI", text: "UEFI" + (uefiOffered ? "" : notHere), enabled: uefiOffered },
        { base: "UEFI with Secure Boot", text: "UEFI with Secure Boot" + (uefiOffered && x86 && hostUsable("OVMF_SECURE_BOOT") ? "" : notHere), enabled: uefiOffered && x86 && hostUsable("OVMF_SECURE_BOOT") }
    ]
    readonly property var displayChoices: [
        { base: "SPICE display", text: "SPICE display" + (has("graphics", "spice") && hostUsable("SPICE") ? "" : notHere), enabled: has("graphics", "spice") && hostUsable("SPICE") },
        { base: "VNC display", text: "VNC display" + (has("graphics", "vnc") && hostUsable("VNC") ? "" : notHere), enabled: has("graphics", "vnc") && hostUsable("VNC") },
        { base: "No display", text: "No display", enabled: true }
    ]
    readonly property var videoChoices: [
        { base: "Video: virtio", text: "Video: virtio" + (has("video", "virtio") ? "" : notHere), enabled: has("video", "virtio") },
        { base: "Video: QXL", text: "Video: QXL" + (x86 && has("video", "qxl") ? "" : notHere), enabled: x86 && has("video", "qxl") },
        { base: "Video: VGA", text: "Video: VGA" + ((x86 || archCode === "ppc64le") && has("video", "vga") ? "" : notHere), enabled: (x86 || archCode === "ppc64le") && has("video", "vga") }
    ]
    readonly property var archChoices: ["x86-64", "ARM 64", "RISC-V 64", "PowerPC 64 LE", "IBM Z"].map((text, i) => {
        const code = ["x86_64", "aarch64", "riscv64", "ppc64le", "s390x"][i]
        const info = capsLoaded && caps.arches ? caps.arches[code] : undefined
        return { base: text, text: info ? text + (info.execution === "NATIVE_KVM" ? " (native)" : info.execution === "EMULATED_TCG" ? " (emulated)" : "") : text + " (not installed)",
                 enabled: !!info && info.execution !== "UNAVAILABLE" }
    })
    readonly property var accelChoices: [
        { base: "Hardware acceleration (KVM)", text: "Hardware acceleration (KVM)", enabled: hostUsable("KVM_DEVICE") && !!archInfo && archInfo.kvm === true },
        { base: "Emulation (slow, any architecture)", text: "Emulation (slow, any architecture)", enabled: !!archInfo && archInfo.tcg === true && !windows }
    ]

    // Everything the host cannot do for this choice, in plain words. Empty means the daemon's own check has a fair chance to pass.
    readonly property var problems: {
        const list = []
        const memory = parseInt(memoryField.text) || 0
        const cpus = parseInt(cpusField.text) || 0
        const disk = parseInt(diskField.text) || 0
        if (!capsLoaded) {
            list.push("Checking what this host can run…")
            return list
        }
        if (caps.libvirtError && caps.libvirtError.length > 0) list.push("libvirt is not reachable: " + caps.libvirtError)
        if (!hostUsable("QEMU_SYSTEM")) list.push("QEMU is not installed: " + hostCap("QEMU_SYSTEM").detail)
        if (!archInfo) list.push("This host has no emulator installed for " + archCode + ".")
        else if (archInfo.execution === "UNAVAILABLE") list.push("libvirt cannot run " + archCode + " guests here.")
        if (!emulated && !accelChoices[0].enabled) {
            if (!hostUsable("KVM_DEVICE")) list.push("KVM is not available: " + hostCap("KVM_DEVICE").detail)
            else if (archInfo) list.push(archCode + " is not native on this host, so it cannot use KVM; choose emulation.")
        }
        if (emulated && archInfo && archInfo.tcg !== true) list.push("Emulation is not available for " + archCode + ".")
        if (firmwareIndex >= 1 && !uefiOffered) list.push(known ? "UEFI firmware is not available on this computer for " + archCode + "." : "UEFI firmware is not available: " + hostCap("OVMF_UEFI").detail)
        if (firmwareIndex === 2 && !hostUsable("OVMF_SECURE_BOOT")) list.push("Secure Boot is not available: " + hostCap("OVMF_SECURE_BOOT").detail)
        if (windows && !hostUsable("SWTPM")) list.push("A Windows 11 guest needs a software TPM: " + hostCap("SWTPM").detail)
        if (windows && known && (archInfo.tpmModels || []).length === 0) list.push("A TPM is not available on this computer for " + archCode + ".")
        if (displayBox.currentIndex === 0 && !hostUsable("SPICE")) list.push("SPICE is not available: " + hostCap("SPICE").detail)
        else if (displayBox.currentIndex === 0 && !has("graphics", "spice") && archCode !== "s390x") list.push("SPICE is not available on this computer for " + archCode + ".")
        if (displayBox.currentIndex === 1 && !hostUsable("VNC")) list.push("VNC is not available: " + hostCap("VNC").detail)
        else if (displayBox.currentIndex === 1 && !has("graphics", "vnc") && archCode !== "s390x") list.push("VNC is not available on this computer for " + archCode + ".")
        if (!videoChoices[videoBox.currentIndex].enabled && archCode !== "s390x") list.push(["virtio", "QXL", "VGA"][videoBox.currentIndex] + " video is not available on this computer for " + archCode + ".")
        if (windows && videoBox.currentIndex === 0) list.push("Windows has no built-in driver for virtio video; choose QXL or VGA.")
        if ((windows || !x86 && mediaField.text.length > 0) && known && !has("diskBuses", windows ? "sata" : "usb") && archCode !== "s390x") list.push((windows ? "SATA disks are" : "USB (for the installer image) is") + " not available on this computer for " + archCode + ".")
        if (folders.length > 0 && !hostUsable("VIRTIOFS")) list.push("Shared folders need virtiofsd: " + hostCap("VIRTIOFS").detail)
        else if (folders.length > 0 && !has("filesystemDrivers", "virtiofs")) list.push("Shared folders are not available on this computer for " + archCode + ".")
        if (networkBox.currentIndex === 2) {
            if (bridgeField.text.length === 0) list.push("Name the bridge to attach to.")
            else if (!bridgeAllowed(bridgeField.text)) list.push("QEMU's bridge helper does not allow the bridge " + bridgeField.text + (bridges.length > 0 ? " (allowed: " + bridges.join(", ") + ")." : " (it allows none)."))
        }
        // Rules the daemon's VmSpec enforces for each architecture, shown before submit.
        if (!x86 && firmwareIndex === 2) list.push("Secure Boot is offered on x86-64 only.")
        if (archCode === "aarch64" && firmwareIndex === 0) list.push("ARM 64 guests boot through UEFI.")
        if (archCode === "s390x" && audioCheck.checked) list.push("IBM Z guests have no sound device.")
        if (archCode === "s390x" && mediaField.text.length > 0) list.push("An IBM Z guest has no USB or SATA bus for an installer image.")
        if (windows) {
            if (archCode !== "x86_64") list.push("Windows 11 guests are supported on x86-64 only.")
            if (memory < 4096) list.push("Windows 11 needs at least 4096 MiB of memory.")
            if (cpus < 2) list.push("Windows 11 needs at least 2 virtual CPUs.")
            if (disk < 64) list.push("Windows 11 needs a disk of at least 64 GiB.")
            if (firmwareIndex === 0) list.push("Windows 11 needs UEFI firmware.")
            if (emulated) list.push("Windows 11 needs hardware acceleration (KVM).")
        }
        if (nameField.text.length > 0 && controller && controller.nameTaken(nameField.text)) list.push("A workload named " + nameField.text + " is already in your list. This page never redefines an existing VM.")
        const free = controller && disk > 0 ? controller.freeDiskGiB(diskPath) : -1
        if (free >= 0 && free < disk + 1) list.push("There is not enough free disk space: the new disk needs " + disk + " GiB and 1 GiB of room, and only " + free.toFixed(1) + " GiB is free where it would go.")
        if (mediaField.text.length > 0 && controller && !controller.fileExists(mediaField.text)) list.push("The installer image does not exist: " + mediaField.text)
        if (driversField.text.length > 0 && controller && !controller.fileExists(driversField.text)) list.push("The driver image does not exist: " + driversField.text)
        if (advancedCheck.checked && pinningField.text.length > 0 && pinningField.text.split(",").length !== cpus) list.push("Pin every virtual CPU or none: " + cpus + " CPUs need " + cpus + " host CPU numbers.")
        return list
    }

    readonly property string isoBus: archCode === "x86_64" ? "SATA" : "USB"
    readonly property bool x86: archCode === "x86_64"
    readonly property var folders: foldersArea.text.split("\n").map(line => line.trim()).filter(line => line.length > 0)
    readonly property string diskPath: controller ? controller.defaultDiskPath(nameField.text) : ""
    readonly property var spec: {
        const disks = [{
            path: diskPath,
            format: "QCOW2",
            bus: windows ? "SATA" : "VIRTIO",
            createSizeGiB: parseInt(diskField.text) || 0
        }]
        // SATA exists on x86-64 only; installer images are CD-ROMs, which need SATA or USB.
        if (mediaField.text.length > 0) disks.push({ path: mediaField.text, cdrom: true, readOnly: true, bus: isoBus })
        if (windows && driversField.text.length > 0) disks.push({ path: driversField.text, cdrom: true, readOnly: true, bus: isoBus })
        const value = {
            name: nameField.text,
            guest: ["LINUX", "WINDOWS_11", "ANDROID", "OTHER"][guestBox.currentIndex],
            // VmSpec reads the enum NAME, not libvirt's architecture name (X86_64, not x86_64).
            arch: ["X86_64", "AARCH64", "RISCV64", "PPC64LE", "S390X"][archBox.currentIndex],
            cpus: parseInt(cpusField.text) || 0,
            memoryMiB: parseInt(memoryField.text) || 0,
            acceleration: emulated ? "TCG" : "KVM",
            firmware: ["BIOS", "UEFI", "UEFI_SECURE_BOOT"][firmwareIndex],
            tpm: windows,
            // Windows has no in-box virtio GPU driver, so choosing Windows selects QXL; the daemon refuses virtio for it.
            video: ["VIRTIO", "QXL", "VGA"][videoBox.currentIndex],
            // An s390x guest has no graphics; it is reached through the serial console.
            display: archCode === "s390x" ? "NONE" : ["SPICE", "VNC", "NONE"][displayBox.currentIndex],
            network: ["USER", "NONE", "BRIDGE"][networkBox.currentIndex],
            disks: disks
        }
        if (networkBox.currentIndex === 2) value.bridge = bridgeField.text
        if (machineBox.currentIndex > 0) value.machine = machineBox.currentText
        if (folders.length > 0) value.shares = folders.map((path, i) => ({ hostDir: path, tag: "host" + (i + 1), readOnly: !writableCheck.checked }))
        if (audioCheck.checked && controller && controller.runtimeDir().length > 0) value.pipewireRuntimeDir = controller.runtimeDir()
        if (advancedCheck.checked) {
            if (pinningField.text.length > 0) value.cpuPinning = pinningField.text.split(",").map(n => parseInt(n.trim()))
            if (hugepagesCheck.checked) value.hugepages = true
            if (iothreadsCheck.checked) value.iothreads = true
        }
        return value
    }
    readonly property bool valid: nameField.text.length > 0 && spec.cpus > 0 && spec.memoryMiB > 0 && spec.disks[0].createSizeGiB > 0 && problems.length === 0
    signal submitted(var spec)

    // The Create stepper fills this form in step by step and reads its spec, so the spec and its rules stay in one place.
    property alias nameText: nameField.text
    property alias guestIndex: guestBox.currentIndex
    property alias cpusText: cpusField.text
    property alias memoryText: memoryField.text
    property alias diskText: diskField.text
    property alias mediaText: mediaField.text
    property alias networkIndex: networkBox.currentIndex
    property alias foldersText: foldersArea.text
    property alias writableChecked: writableCheck.checked
    property alias audioChecked: audioCheck.checked
    function browseMedia() { browse(mediaField) }

    function applyWindowsDefaults() {
        if ((parseInt(diskField.text) || 0) < 64) diskField.text = "64"
        if ((parseInt(memoryField.text) || 0) < 4096) memoryField.text = "4096"
        if ((parseInt(cpusField.text) || 0) < 2) cpusField.text = "2"
        archBox.currentIndex = 0
        accelBox.currentIndex = 0
    }

    implicitWidth: 360
    implicitHeight: column.implicitHeight + footer.implicitHeight + 3 * LavenderPalette.spacing
    color: LavenderPalette.surface
    Component.onCompleted: if (controller) controller.loadCapabilities()

    // The model is set once, from the fixed names, so a change in what the host offers never resets the person's selection:
    // only the shown text and whether an entry can be picked follow `choices`.
    component Choice: RUi.ComboBox {
        id: combo
        property var choices: []
        property int initialIndex: 0
        scroller: form.scroller
        width: parent.width
        model: []
        displayText: currentIndex >= 0 && currentIndex < choices.length ? choices[currentIndex].text : ""
        Component.onCompleted: {
            model = choices.map(entry => entry.base)
            currentIndex = initialIndex
        }
        delegate: Component {
            ItemDelegate {
                required property var modelData
                required property int index
                width: parent ? parent.width : 0
                text: combo.choices[index] ? combo.choices[index].text : modelData
                enabled: !combo.choices[index] || combo.choices[index].enabled !== false
                highlighted: ListView.isCurrentItem
            }
        }
    }

    // The fields scroll (with a visible bar); the problems and the Create button stay in view below them.
    readonly property Flickable scroller: scroll.contentItem
    ScrollView {
        id: scroll
        objectName: "vmScroll"
        anchors.top: parent.top
        anchors.left: parent.left
        anchors.right: parent.right
        anchors.bottom: footer.top
        anchors.margins: LavenderPalette.spacing
        clip: true
        contentWidth: availableWidth
        ScrollBar.vertical.policy: ScrollBar.AlwaysOn

    Column {
        id: column
        width: scroll.availableWidth
        spacing: LavenderPalette.spacing

        TextField { id: nameField; objectName: "vmNameField"; width: parent.width; placeholderText: "Name" }
        RUi.ComboBox {
            scroller: form.scroller
            id: guestBox; objectName: "guestBox"; width: parent.width
            model: ["Linux", "Windows 11 (UEFI and a software TPM)", "Android for a computer", "Other operating system"]
            onCurrentIndexChanged: if (currentIndex === 1) { form.applyWindowsDefaults(); firmwareBox.currentIndex = 1; videoBox.currentIndex = 1 } else { videoBox.currentIndex = 0 }
        }
        Choice { id: archBox; objectName: "archBox"; choices: form.archChoices }
        Choice { id: accelBox; objectName: "accelBox"; choices: form.accelChoices }
        Label {
            objectName: "evidenceLabel"
            width: parent.width
            wrapMode: Text.Wrap
            font.pixelSize: LavenderPalette.fontSizeSmall
            color: LavenderPalette.textMuted
            text: !form.capsLoaded ? "Checking what this host can run…"
                  : "KVM: " + form.hostCap("KVM_DEVICE").detail + ". " + (form.archInfo ? form.archCode + " here: " + form.archInfo.execution.toLowerCase().split("_").join(" ") + "." : form.archCode + ": no emulator.")
        }
        Label {
            objectName: "performanceWarning"
            visible: form.capsLoaded && (form.emulated || (!!form.archInfo && form.archInfo.kvm !== true))
            width: parent.width
            wrapMode: Text.Wrap
            color: LavenderPalette.caution
            // SPEC 3b: say so up front, with the reason, rather than booting slowly in silence.
            text: !form.capsLoaded ? "" :
                  (!hostUsable("KVM_DEVICE")
                   ? "Hardware acceleration is not available here (" + hostCap("KVM_DEVICE").detail + "), so this guest runs in software emulation and will be much slower."
                   : (form.archInfo && form.archInfo.kvm !== true && form.archCode !== (caps.hostArch || "")
                      ? "This guest is a different architecture from this computer (" + (caps.hostArch || "unknown") + "), so it always runs in software emulation and will be much slower."
                      : "Emulation was chosen, so this guest runs in software and will be much slower than with hardware acceleration.")) + " It works; it will not feel fast."
        }
        TextField { id: cpusField; objectName: "vmCpusField"; width: parent.width; placeholderText: "Virtual CPUs"; text: "2"; validator: IntValidator { bottom: 1; top: 256 } }
        TextField { id: memoryField; objectName: "vmMemoryField"; width: parent.width; placeholderText: "Memory in MiB"; text: "4096"; validator: IntValidator { bottom: 64; top: 4194304 } }
        TextField { id: diskField; objectName: "vmDiskField"; width: parent.width; placeholderText: "New disk size in GiB"; text: "32"; validator: IntValidator { bottom: 1; top: 65536 } }
        Choice { id: firmwareBox; objectName: "firmwareBox"; initialIndex: 1; choices: form.firmwareChoices }
        Choice { id: displayBox; objectName: "displayBox"; choices: form.displayChoices }
        Choice { id: videoBox; objectName: "videoBox"; choices: form.videoChoices }
        Label {
            objectName: "s390xNote"
            visible: form.archCode === "s390x"
            width: parent.width
            wrapMode: Text.Wrap
            color: LavenderPalette.textMuted
            text: "IBM Z guests have no graphics, so the display is none; use the serial console."
        }
        RUi.ComboBox { scroller: form.scroller; id: networkBox; objectName: "networkBox"; width: parent.width; model: ["Network through the host (user mode)", "No network", "Host bridge"] }
        TextField { id: bridgeField; objectName: "bridgeField"; width: parent.width; visible: networkBox.currentIndex === 2; placeholderText: "Bridge name, such as virbr0" }
        Row {
            width: parent.width
            spacing: LavenderPalette.spacing
            TextField { id: mediaField; objectName: "vmMediaField"; width: parent.width - browseButton.width - parent.spacing; placeholderText: "Installer image (ISO), optional" }
            Button { id: browseButton; objectName: "browseMediaButton"; text: "Browse"; onClicked: form.browse(mediaField) }
        }
        Row {
            width: parent.width
            spacing: LavenderPalette.spacing
            visible: form.windows
            TextField { id: driversField; objectName: "vmDriversField"; width: parent.width - browseDriversButton.width - parent.spacing; placeholderText: "virtio-win driver ISO, optional" }
            Button { id: browseDriversButton; objectName: "browseDriversButton"; text: "Browse"; onClicked: form.browse(driversField) }
        }
        Label {
            objectName: "windowsNote"
            visible: form.windows
            width: parent.width
            wrapMode: Text.Wrap
            color: LavenderPalette.textMuted
            text: "Windows 11 needs 4096 MiB, 2 CPUs and a 64 GiB disk at least. The disk is attached as SATA and the display as QXL so the installer needs no drivers; add the virtio-win ISO to install them afterwards."
        }
        TextArea { id: foldersArea; objectName: "vmFoldersArea"; width: parent.width; placeholderText: "Folders to share with the guest, one absolute path per line (needs virtiofsd)"; implicitHeight: 56 }
        RUi.CheckBox { id: writableCheck; objectName: "vmWritableCheck"; text: "Let the guest change files in those folders"; visible: form.folders.length > 0 }
        RUi.CheckBox { id: audioCheck; objectName: "vmAudioCheck"; text: "Play the guest's sound on this desktop" }
        RUi.CheckBox { id: advancedCheck; objectName: "advancedCheck"; text: "Advanced" }
        Column {
            width: parent.width
            spacing: LavenderPalette.spacing
            visible: advancedCheck.checked
            RUi.ComboBox {
                scroller: form.scroller
                id: machineBox; objectName: "machineBox"; width: parent.width
                model: ["Default machine type"].concat(form.archInfo && form.archInfo.machines ? form.archInfo.machines : [])
            }
            TextField { id: pinningField; objectName: "pinningField"; width: parent.width; placeholderText: "Pin virtual CPUs to host CPUs, such as 2,3 (optional)" }
            RUi.CheckBox { id: hugepagesCheck; objectName: "hugepagesCheck"; text: "Back memory with huge pages (fails to start if none are reserved)" }
            RUi.CheckBox { id: iothreadsCheck; objectName: "iothreadsCheck"; text: "Run disk I/O in its own thread" }
        }
        Label {
            objectName: "vmNoteLabel"
            width: parent.width
            wrapMode: Text.Wrap
            color: LavenderPalette.textMuted
            text: "The disk is created under your data folder and is never deleted by this page. The VM is defined, then enrolled, then listed; each result is shown separately."
        }
    }
    }

    Column {
        id: footer
        anchors.left: parent.left
        anchors.right: parent.right
        anchors.bottom: parent.bottom
        anchors.margins: LavenderPalette.spacing
        spacing: LavenderPalette.spacing
        Repeater {
            model: form.problems
            Label {
                required property var modelData
                objectName: "problemItem"
                width: footer.width
                wrapMode: Text.Wrap
                color: LavenderPalette.caution
                text: modelData
            }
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

    // The file dialog lives in its own file and is loaded on demand, so a system without it still has the typed path.
    Loader { id: picker; active: false }
    function browse(field) {
        picker.source = "qrc:/Lavender/Containers/IsoPicker.qml"
        picker.active = true
        if (picker.item) {
            picker.item.chosen.connect(path => { field.text = path; picker.active = false })
        }
    }
}
