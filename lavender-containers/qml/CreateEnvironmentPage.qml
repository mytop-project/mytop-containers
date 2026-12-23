import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// Making a new environment, one decision at a time: start, provider, base, name, resources, network, storage, review, then the
// build. A step the provider cannot do is left out, never shown disabled. The container and virtual machine forms stay the engine
// that holds the values and builds the spec the daemon reads, so the rules live once; Customize shows the full form.
// Shared by the Environment Manager window and the Settings module.
Rectangle {
    id: flow

    required property var manager
    /// For a narrow or touch presentation (Lilac): the step list collapses to "Step n of m".
    property bool compact: false
    /// "start", "steps", "custom" or "progress".
    property string mode: "start"
    /// Whether the container is made by Distrobox (the service's Distrobox provider, tracker #994) instead of plain Podman.
    property bool viaDistrobox: false
    /// An image to start from (Templates and images): opens the steps on a container with this base filled in.
    property string initialImage: ""
    /// The service's providers report says Distrobox can create boxes here.
    readonly property bool distroboxAvailable: !!manager.providers.providers
                                               && manager.providers.providers.some(p => p.id === "distrobox" && String(p.status).toUpperCase() === "AVAILABLE")
    /// "container" or "vm"; empty until chosen.
    property string provider: ""
    property int stepIndex: 0
    property string submittedName: ""
    property int elapsed: 0
    property string preset: ""
    property bool exactValues: false

    signal closed()
    /// The person chose to add an existing environment instead of creating one.
    signal enrollRequested()

    readonly property var steps: [
        { key: "provider", title: "What for" },
        { key: "base", title: "What it starts from" },
        { key: "name", title: "Name" },
        { key: "resources", title: "Size" },
        { key: "network", title: "Network" },
        { key: "storage", title: "Storage and folders" },
        { key: "review", title: "Review" }
    ]
    /// What the person wants to run. Each recommends a kind and sets the defaults that fit; the kind can still be chosen
    /// directly below, and everything stays editable in the later steps.
    readonly property var intents: [
        { id: "tool", title: "A command-line tool box", note: "A container for development and everyday tools.", kind: "container", display: false, audio: false },
        { id: "desktop-app", title: "A desktop app in a container", note: "A container that shows its windows and plays sound on this desktop.", kind: "container", display: true, audio: true },
        { id: "service", title: "A background service", note: "A container with no windows.", kind: "container", display: false, audio: false },
        { id: "linux-desktop", title: "A Linux desktop", note: "A whole Linux computer in a virtual machine.", kind: "vm", guest: 0, audio: true },
        { id: "windows", title: "Windows 11", note: "A virtual machine. You bring your own Windows installer.", kind: "vm", guest: 1, audio: true },
        { id: "other", title: "Another kind of computer", note: "A virtual machine for Android, an appliance or something else.", kind: "vm", guest: 0, audio: false }
    ]
    property string intent: ""
    readonly property string stepKey: steps[stepIndex].key
    /// Well-known base images, searchable in the base step. Anything else can still be typed in. Images already on this
    /// computer are not listed: the daemon has no operation for them yet.
    readonly property var imageCatalog: [
        { name: "Fedora Toolbox", note: "Fedora with the usual development tools", ref: "registry.fedoraproject.org/fedora-toolbox:44" },
        { name: "Fedora", note: "Plain Fedora", ref: "registry.fedoraproject.org/fedora:44" },
        { name: "Ubuntu Toolbox", note: "Ubuntu 24.04 LTS for toolbox-style use", ref: "quay.io/toolbx/ubuntu-toolbox:24.04" },
        { name: "Debian Toolbox", note: "Debian 12 for toolbox-style use", ref: "quay.io/toolbx-images/debian-toolbox:12" },
        { name: "Arch Linux Toolbox", note: "Rolling Arch Linux", ref: "quay.io/toolbx/arch-toolbox:latest" },
        { name: "openSUSE Tumbleweed", note: "Rolling openSUSE", ref: "registry.opensuse.org/opensuse/tumbleweed:latest" },
        { name: "Alpine", note: "Very small, musl based", ref: "docker.io/library/alpine:latest" },
        { name: "Debian", note: "Plain Debian stable", ref: "docker.io/library/debian:stable-slim" }
    ]
    readonly property string imageQuery: (engine && !isVm ? engine.imageText : "").trim().toLowerCase()
    /// What this computer's Podman already holds, narrowed by what was typed.
    readonly property var localMatches: (manager.localImages || []).filter(e => imageQuery.length === 0 || e.reference.toLowerCase().indexOf(imageQuery) >= 0)
    readonly property var catalogMatches: imageQuery.length === 0 ? imageCatalog
        : imageCatalog.filter(e => e.name.toLowerCase().indexOf(imageQuery) >= 0 || e.ref.toLowerCase().indexOf(imageQuery) >= 0 || e.note.toLowerCase().indexOf(imageQuery) >= 0)
    readonly property int imageMatchCount: localMatches.length + catalogMatches.length
    readonly property bool narrow: compact || width < 520
    readonly property var engine: provider === "vm" ? vmLoader.item : (provider === "container" && containerLoader.item ? containerLoader.item.form : null)
    readonly property bool isVm: provider === "vm"
    readonly property var creation: manager.creation
    readonly property string shownName: submittedName.length > 0 ? submittedName : (creation && creation.name ? creation.name : "the environment")
    readonly property var problems: {
        const list = []
        if (engine && isVm && engine.problems) for (const p of engine.problems) list.push(p)
        if (manager.validation && manager.validation.ok === false && manager.validation.problems) for (const p of manager.validation.problems) list.push(p)
        return list
    }

    color: LavenderPalette.surface
    implicitWidth: 560
    implicitHeight: 480

    function clock(seconds) {
        const m = Math.floor(seconds / 60)
        const s = seconds % 60
        return m + ":" + (s < 10 ? "0" : "") + s
    }

    onEngineChanged: if (engine && !isVm && initialImage.length > 0 && engine.imageText.length === 0) engine.imageText = initialImage
    function startFromImage() {
        mode = "steps"
        chooseIntent(intents[0])
        Qt.callLater(function() {
            if (flow.engine) flow.engine.imageText = flow.initialImage
            flow.stepIndex = 1
        })
    }

    function chooseIntent(it) {
        intent = it.id
        viaDistrobox = false
        choose(it.kind)
        Qt.callLater(function() {
            if (!flow.engine) return
            if (it.kind === "container") {
                flow.engine.displayChecked = it.display
                flow.engine.audioChecked = it.audio
            } else {
                flow.engine.guestIndex = it.guest
                flow.engine.audioChecked = it.audio
            }
        })
    }

    function choose(kind) {
        provider = kind
        if (kind === "container") manager.loadLocalImages()
        preset = ""
        exactValues = false
    }

    function canAdvance() {
        if (!engine && stepKey !== "provider") return false
        switch (stepKey) {
        case "provider": return provider.length > 0
        case "base": return isVm ? true : engine.imageText.trim().length > 0
        case "name": return engine.nameText.trim().length > 0 && !manager.nameTaken(engine.nameText.trim())
        default: return true
        }
    }

    function applyPreset(name) {
        preset = name
        if (!engine) return
        if (isVm) {
            const sizes = { light: [1, 2048, 16], standard: [2, 4096, 32], heavy: [4, 8192, 64] }[name]
            // Windows needs more than a preset may give; the form raises it to its own minimums on choosing Windows.
            engine.cpusText = String(sizes[0])
            engine.memoryText = String(sizes[1])
            engine.diskText = String(sizes[2])
        } else {
            const limits = { none: ["", ""], light: ["1024", "1"], standard: ["4096", "2"], heavy: ["8192", "4"] }[name]
            engine.memoryText = limits[0]
            engine.cpusText = limits[1]
        }
    }

    function submit() {
        if (!engine || manager.creating) return
        const spec = engine.spec
        submittedName = spec.name
        mode = "progress"
        if (isVm) manager.createVm(spec.name, JSON.stringify(spec))
        else if (viaDistrobox) manager.createDistrobox(spec.name, spec.image)
        else manager.createContainer(spec.name, JSON.stringify(spec))
    }

    function reachLine() {
        if (!engine) return ""
        if (viaDistrobox && !isVm) return "Can reach: your home folder, this desktop's display and sound, and the network, as Distrobox sets it up. Distrobox uses only the name and image chosen here."
        const items = []
        if (isVm) {
            const folders = engine.foldersText.split("\n").map(l => l.trim()).filter(l => l.length > 0)
            for (const f of folders) items.push(f + (engine.writableChecked ? " (read and write)" : " (read only)"))
            if (engine.audioChecked) items.push("your sound")
            items.push(engine.networkIndex === 1 ? "no network" : "the internet")
        } else {
            for (const s of engine.sharing) items.push(s)
            items.push(["the internet", "the host network", "no network"][engine.networkIndex])
        }
        return "Can reach: " + items.join(", ") + "."
    }

    function summary() {
        if (!engine) return []
        const lines = []
        lines.push(["Name", engine.nameText])
        lines.push(["Kind", isVm ? "Virtual machine" : "Container"])
        if (isVm) {
            lines.push(["Starts from", engine.mediaText.length > 0 ? engine.mediaText : "an empty disk (install later)"])
            lines.push(["Size", engine.cpusText + " CPUs, " + engine.memoryText + " MiB memory, " + engine.diskText + " GiB disk"])
            lines.push(["Network", engine.networkIndex === 1 ? "No network" : "Internet only"])
        } else {
            lines.push(["Starts from", engine.imageText])
            const hasLimits = engine.memoryText.length > 0 || engine.cpusText.length > 0
            lines.push(["Size", hasLimits ? ((engine.cpusText || "no") + " CPUs, " + (engine.memoryText || "no limit on") + " MiB memory") : "No limit"])
            lines.push(["Network", ["Internet only", "Same as this computer", "No network"][engine.networkIndex]])
        }
        return lines
    }

    Component.onCompleted: {
        if (manager.creating) mode = "progress"
        else if (initialImage.length > 0) startFromImage()
        manager.loadProviders()
    }

    Connections {
        target: flow.manager
        function onCreatingChanged() {
            if (flow.manager.creating) {
                flow.elapsed = 0
                flow.mode = "progress"
            }
        }
    }
    Connections {
        target: flow.engine
        function onSubmitted() { flow.submit() }
    }
    Timer {
        interval: 1000
        repeat: true
        running: flow.manager.creating
        onTriggered: flow.elapsed += 1
    }
    TextEdit { id: clipboard; visible: false }

    ColumnLayout {
        anchors.fill: parent
        spacing: 0

        RowLayout {
            Layout.fillWidth: true
            Layout.margins: LavenderPalette.spacing
            Button {
                objectName: "createBack"
                text: "Back to environments"
                onClicked: flow.closed()
            }
            Label {
                Layout.fillWidth: true
                objectName: "createTitle"
                text: flow.mode === "progress" ? (flow.manager.creating ? "Creating " + flow.shownName : "Result for " + flow.shownName)
                      : flow.mode === "start" ? "Add an environment"
                      : flow.narrow ? "Step " + (flow.stepIndex + 1) + " of " + flow.steps.length + ": " + flow.steps[flow.stepIndex].title
                      : "Create an environment"
                color: LavenderPalette.textPrimary
                font.bold: true
                elide: Text.ElideRight
            }
        }

        RowLayout {
            Layout.fillWidth: true
            Layout.fillHeight: true
            spacing: 0

            // The step list.
            Column {
                objectName: "stepList"
                visible: flow.mode === "steps" && !flow.narrow
                Layout.alignment: Qt.AlignTop
                Layout.preferredWidth: 180
                Layout.margins: LavenderPalette.spacing
                spacing: LavenderPalette.spacing / 2
                Repeater {
                    model: flow.steps
                    Label {
                        required property var modelData
                        required property int index
                        objectName: "stepItem"
                        width: parent.width
                        elide: Text.ElideRight
                        text: (index < flow.stepIndex ? "✓ " : (index + 1) + ". ") + modelData.title
                        color: index === flow.stepIndex ? LavenderPalette.lavender : (index < flow.stepIndex ? LavenderPalette.textPrimary : LavenderPalette.textMuted)
                        font.bold: index === flow.stepIndex
                    }
                }
            }

            Item {
                id: content
                Layout.fillWidth: true
                Layout.fillHeight: true

                // ---- Start ----
                Column {
                    objectName: "startPane"
                    visible: flow.mode === "start"
                    anchors.fill: parent
                    anchors.margins: LavenderPalette.spacing
                    spacing: LavenderPalette.spacing
                    Label { width: parent.width; wrapMode: Text.Wrap; color: LavenderPalette.textMuted; text: "How do you want to start?" }
                    Button {
                        objectName: "startNew"
                        width: parent.width
                        text: "Create a new one\nA container or a virtual machine on this computer."
                        onClicked: { flow.mode = "steps"; flow.stepIndex = 0 }
                    }
                    Button {
                        objectName: "startExisting"
                        width: parent.width
                        text: "Add one that already exists\nIt is added to the list. Nothing about it changes."
                        onClicked: { flow.enrollRequested(); flow.closed() }
                    }
                }

                // ---- Steps ----
                ScrollView {
                    id: stepScroll
                    objectName: "stepPane"
                    visible: flow.mode === "steps"
                    anchors.fill: parent
                    anchors.margins: LavenderPalette.spacing
                    anchors.bottomMargin: navRow.height + 2 * LavenderPalette.spacing
                    clip: true
                    contentWidth: availableWidth

                    Column {
                        width: stepScroll.availableWidth
                        spacing: LavenderPalette.spacing

                        // provider
                        Column {
                            width: parent.width
                            visible: flow.stepKey === "provider"
                            spacing: LavenderPalette.spacing
                            Label { width: parent.width; wrapMode: Text.Wrap; color: LavenderPalette.textPrimary; text: "What do you want to run?" }
                            Repeater {
                                model: flow.intents
                                Button {
                                    required property var modelData
                                    objectName: "intent"
                                    width: parent.width
                                    checkable: true
                                    autoExclusive: true
                                    checked: flow.intent === modelData.id
                                    text: modelData.title + "\n" + modelData.note + " (" + (modelData.kind === "vm" ? "virtual machine" : "container") + ")"
                                    onClicked: flow.chooseIntent(modelData)
                                }
                            }
                            Label { width: parent.width; wrapMode: Text.Wrap; color: LavenderPalette.textMuted; topPadding: LavenderPalette.spacing; text: "Or choose the kind directly. Both are equal choices; they differ in what they are good for." }
                            Button {
                                objectName: "chooseContainer"
                                width: parent.width
                                checkable: true
                                autoExclusive: true
                                checked: flow.provider === "container" && !flow.viaDistrobox
                                text: "Container\nStarts quickly and shares this computer's core. Good for tools and everyday apps."
                                onClicked: { flow.intent = ""; flow.viaDistrobox = false; flow.choose("container") }
                            }
                            // Shown only when the service says Distrobox can create boxes here. Providers are equal: listed, never ranked.
                            Button {
                                objectName: "chooseDistrobox"
                                visible: flow.distroboxAvailable
                                width: parent.width
                                checkable: true
                                autoExclusive: true
                                checked: flow.provider === "container" && flow.viaDistrobox
                                text: "Distrobox box (Integrated)\nA container made by Distrobox that shares your home folder and desktop. Good for tools from another Linux."
                                onClicked: { flow.intent = ""; flow.viaDistrobox = true; flow.choose("container") }
                            }
                            Button {
                                objectName: "chooseVm"
                                width: parent.width
                                checkable: true
                                autoExclusive: true
                                checked: flow.provider === "vm"
                                text: "Virtual machine\nA whole computer of its own, installed from an image. Good for another operating system."
                                onClicked: { flow.intent = ""; flow.viaDistrobox = false; flow.choose("vm") }
                            }
                            Label { width: parent.width; wrapMode: Text.Wrap; color: LavenderPalette.textMuted; font.pixelSize: LavenderPalette.fontSizeSmall; text: "Details: a container runs under your user in rootless Podman; a virtual machine runs in your libvirt user session. Neither needs administrator rights." }
                        }

                        // base
                        Column {
                            width: parent.width
                            visible: flow.stepKey === "base" && !!flow.engine
                            spacing: LavenderPalette.spacing
                            Label { width: parent.width; wrapMode: Text.Wrap; color: LavenderPalette.textPrimary; text: flow.isVm ? "Which operating system, and from what installer?" : "Which image should it start from?" }
                            TextField {
                                objectName: "imageField"
                                width: parent.width
                                visible: !flow.isVm
                                placeholderText: "Search the list, or type any image reference"
                                text: flow.engine && !flow.isVm ? flow.engine.imageText : ""
                                onTextEdited: if (flow.engine && !flow.isVm) flow.engine.imageText = text
                            }
                            Label { objectName: "localHeader"; visible: !flow.isVm && flow.localMatches.length > 0; width: parent.width; color: LavenderPalette.textMuted; font.pixelSize: LavenderPalette.fontSizeSmall; font.bold: true; text: "ON THIS COMPUTER" }
                            Repeater {
                                model: !flow.isVm ? flow.localMatches : []
                                Button {
                                    required property var modelData
                                    objectName: "localImageChoice"
                                    width: parent.width
                                    checkable: true
                                    autoExclusive: true
                                    checked: !!flow.engine && flow.engine.imageText === modelData.reference
                                    text: modelData.reference + "\nAlready here: nothing is downloaded"
                                    onClicked: if (flow.engine) { flow.engine.imageText = modelData.reference; flow.engine.pullChecked = false }
                                }
                            }
                            Label { objectName: "catalogHeader"; visible: !flow.isVm && flow.catalogMatches.length > 0; width: parent.width; color: LavenderPalette.textMuted; font.pixelSize: LavenderPalette.fontSizeSmall; font.bold: true; text: "SUGGESTED" }
                            Repeater {
                                model: !flow.isVm ? flow.catalogMatches : []
                                Button {
                                    required property var modelData
                                    objectName: "imageChoice"
                                    width: parent.width
                                    checkable: true
                                    autoExclusive: true
                                    checked: !!flow.engine && flow.engine.imageText === modelData.ref
                                    text: modelData.name + "\n" + modelData.note + " (" + modelData.ref + "). Downloaded when created."
                                    onClicked: if (flow.engine) { flow.engine.imageText = modelData.ref; flow.engine.pullChecked = true }
                                }
                            }
                            Label {
                                objectName: "noImageMatch"
                                visible: !flow.isVm && flow.imageMatchCount === 0
                                width: parent.width
                                wrapMode: Text.Wrap
                                color: LavenderPalette.textMuted
                                text: "No image matches \u201c" + (flow.engine ? flow.engine.imageText.trim() : "") + "\u201d. It is used as the image address you typed."
                            }
                            LavenderCheckBox {
                                objectName: "pullToggle"
                                visible: !flow.isVm
                                text: "Download the image if it is missing"
                                checked: flow.engine && !flow.isVm ? flow.engine.pullChecked : false
                                onToggled: if (flow.engine && !flow.isVm) flow.engine.pullChecked = checked
                            }
                            Label { visible: !flow.isVm; width: parent.width; wrapMode: Text.Wrap; color: LavenderPalette.textMuted; font.pixelSize: LavenderPalette.fontSizeSmall; text: "An image that is not signed is refused unless your container policy accepts it; the review step says so before anything is made." }
                            Row {
                                visible: flow.isVm
                                spacing: LavenderPalette.spacing
                                Button { objectName: "guestLinux"; text: "Linux"; checkable: true; autoExclusive: true; checked: !!flow.engine && flow.isVm && flow.engine.guestIndex === 0; onClicked: if (flow.engine && flow.isVm) flow.engine.guestIndex = 0 }
                                Button { objectName: "guestWindows"; text: "Windows 11"; checkable: true; autoExclusive: true; checked: !!flow.engine && flow.isVm && flow.engine.guestIndex === 1; onClicked: if (flow.engine && flow.isVm) flow.engine.guestIndex = 1 }
                            }
                            Row {
                                visible: flow.isVm
                                width: parent.width
                                spacing: LavenderPalette.spacing
                                TextField {
                                    objectName: "mediaField"
                                    width: parent.width - browseButton.width - parent.spacing
                                    placeholderText: "Installer image (ISO), optional"
                                    text: flow.engine && flow.isVm ? flow.engine.mediaText : ""
                                    onTextEdited: if (flow.engine && flow.isVm) flow.engine.mediaText = text
                                }
                                Button { id: browseButton; objectName: "browseInstaller"; text: "Browse"; onClicked: if (flow.engine && flow.isVm) flow.engine.browseMedia() }
                            }
                            Label { visible: flow.isVm; width: parent.width; wrapMode: Text.Wrap; color: LavenderPalette.textMuted; font.pixelSize: LavenderPalette.fontSizeSmall; text: "Leave the installer empty to make a blank disk and attach an installer later." }
                        }

                        // name
                        Column {
                            width: parent.width
                            visible: flow.stepKey === "name" && !!flow.engine
                            spacing: LavenderPalette.spacing
                            Label { width: parent.width; wrapMode: Text.Wrap; color: LavenderPalette.textPrimary; text: "What should it be called?" }
                            TextField {
                                objectName: "nameField"
                                width: parent.width
                                placeholderText: "Name"
                                text: flow.engine ? flow.engine.nameText : ""
                                onTextEdited: if (flow.engine) flow.engine.nameText = text
                            }
                            Label {
                                objectName: "nameTaken"
                                visible: !!flow.engine && flow.engine.nameText.trim().length > 0 && flow.manager.nameTaken(flow.engine.nameText.trim())
                                width: parent.width
                                wrapMode: Text.Wrap
                                color: LavenderPalette.caution
                                text: "An environment with that name is already in your list. Choose another name."
                            }
                        }

                        // resources
                        Column {
                            width: parent.width
                            visible: flow.stepKey === "resources" && !!flow.engine
                            spacing: LavenderPalette.spacing
                            Label { width: parent.width; wrapMode: Text.Wrap; color: LavenderPalette.textPrimary; text: flow.isVm ? "How big should it be?" : "Should it be limited?" }
                            Flow {
                                width: parent.width
                                spacing: LavenderPalette.spacing
                                Button { objectName: "presetNone"; visible: !flow.isVm; text: "No limit"; checkable: true; autoExclusive: true; checked: flow.preset === "none" || (!flow.isVm && flow.preset === ""); onClicked: flow.applyPreset("none") }
                                Button { objectName: "presetLight"; text: "Light"; checkable: true; autoExclusive: true; checked: flow.preset === "light"; onClicked: flow.applyPreset("light") }
                                Button { objectName: "presetStandard"; text: "Standard"; checkable: true; autoExclusive: true; checked: flow.preset === "standard" || (flow.isVm && flow.preset === ""); onClicked: flow.applyPreset("standard") }
                                Button { objectName: "presetHeavy"; text: "Heavy"; checkable: true; autoExclusive: true; checked: flow.preset === "heavy"; onClicked: flow.applyPreset("heavy") }
                            }
                            Label {
                                width: parent.width
                                wrapMode: Text.Wrap
                                color: LavenderPalette.textMuted
                                text: flow.isVm ? "Light is 1 CPU, 2 GiB memory and a 16 GiB disk. Standard is 2, 4 and 32. Heavy is 4, 8 and 64."
                                                : "Light is 1 CPU and 1 GiB of memory, Standard is 2 and 4, Heavy is 4 and 8. A limit only holds when your user session lets containers use it."
                            }
                            Label {
                                objectName: "freeSpace"
                                visible: flow.isVm && !!flow.engine && flow.manager.freeDiskGiB(flow.engine.diskPath) >= 0
                                width: parent.width
                                wrapMode: Text.Wrap
                                color: LavenderPalette.textMuted
                                text: flow.isVm && flow.engine ? "Free space where the disk goes: " + flow.manager.freeDiskGiB(flow.engine.diskPath).toFixed(1) + " GiB." : ""
                            }
                            LavenderCheckBox { objectName: "exactToggle"; text: "Set exact values"; checked: flow.exactValues; onToggled: flow.exactValues = checked }
                            Column {
                                width: parent.width
                                visible: flow.exactValues
                                spacing: LavenderPalette.spacing
                                TextField { objectName: "exactCpus"; width: parent.width; placeholderText: flow.isVm ? "Virtual CPUs" : "CPU limit, such as 2 or 0.5 (optional)"; text: flow.engine ? flow.engine.cpusText : ""; onTextEdited: if (flow.engine) flow.engine.cpusText = text }
                                TextField { objectName: "exactMemory"; width: parent.width; placeholderText: flow.isVm ? "Memory in MiB" : "Memory limit in MiB (optional)"; text: flow.engine ? flow.engine.memoryText : ""; onTextEdited: if (flow.engine) flow.engine.memoryText = text }
                                TextField { objectName: "exactDisk"; width: parent.width; visible: flow.isVm; placeholderText: "New disk size in GiB"; text: flow.engine && flow.isVm ? flow.engine.diskText : ""; onTextEdited: if (flow.engine && flow.isVm) flow.engine.diskText = text }
                            }
                        }

                        // network
                        Column {
                            width: parent.width
                            visible: flow.stepKey === "network" && !!flow.engine
                            spacing: LavenderPalette.spacing
                            Label { width: parent.width; wrapMode: Text.Wrap; color: LavenderPalette.textPrimary; text: "How should it reach the network?" }
                            Button { objectName: "netInternet"; width: parent.width; checkable: true; autoExclusive: true; checked: !!flow.engine && flow.engine.networkIndex === 0; text: "Internet only\nIt can go online but cannot see other things on your network."; onClicked: if (flow.engine) flow.engine.networkIndex = 0 }
                            Button { objectName: "netHost"; width: parent.width; visible: !flow.isVm; checkable: true; autoExclusive: true; checked: !!flow.engine && !flow.isVm && flow.engine.networkIndex === 1; text: "Same as this computer\nIt uses this computer's network directly."; onClicked: if (flow.engine && !flow.isVm) flow.engine.networkIndex = 1 }
                            Button { objectName: "netNone"; width: parent.width; checkable: true; autoExclusive: true; checked: !!flow.engine && flow.engine.networkIndex === (flow.isVm ? 1 : 2); text: "No network\nIt cannot connect to anything."; onClicked: if (flow.engine) flow.engine.networkIndex = flow.isVm ? 1 : 2 }
                        }

                        // storage
                        Column {
                            width: parent.width
                            visible: flow.stepKey === "storage" && !!flow.engine
                            spacing: LavenderPalette.spacing
                            Label { width: parent.width; wrapMode: Text.Wrap; color: LavenderPalette.textPrimary; text: "What on this computer can it see?" }
                            Button { objectName: "homeOwn"; width: parent.width; visible: !flow.isVm; checkable: true; autoExclusive: true; checked: !!flow.engine && !flow.isVm && flow.engine.homeIndex === 0; text: "Its own home folder\nNothing of yours is shared."; onClicked: if (flow.engine && !flow.isVm) flow.engine.homeIndex = 0 }
                            Button { objectName: "homeRead"; width: parent.width; visible: !flow.isVm; checkable: true; autoExclusive: true; checked: !!flow.engine && !flow.isVm && flow.engine.homeIndex === 1; text: "Your home folder, read only\nIt can read your files but not change them."; onClicked: if (flow.engine && !flow.isVm) flow.engine.homeIndex = 1 }
                            Button { objectName: "homeWrite"; width: parent.width; visible: !flow.isVm; checkable: true; autoExclusive: true; checked: !!flow.engine && !flow.isVm && flow.engine.homeIndex === 2; text: "Your home folder, read and write\nIt can change your files."; onClicked: if (flow.engine && !flow.isVm) flow.engine.homeIndex = 2 }
                            TextArea {
                                objectName: "foldersArea"
                                width: parent.width
                                implicitHeight: 64
                                placeholderText: "Other folders to share, one absolute path per line (optional)"
                                text: flow.engine ? flow.engine.foldersText : ""
                                onTextChanged: if (flow.engine && flow.engine.foldersText !== text) flow.engine.foldersText = text
                            }
                            LavenderCheckBox { objectName: "foldersWritable"; text: "Let it change files in those folders"; checked: !!flow.engine && flow.engine.writableChecked; onToggled: if (flow.engine) flow.engine.writableChecked = checked }
                            LavenderCheckBox { objectName: "showWindows"; visible: !flow.isVm; text: "Show its windows on my display"; checked: !!flow.engine && !flow.isVm && flow.engine.displayChecked; onToggled: if (flow.engine && !flow.isVm) flow.engine.displayChecked = checked }
                            LavenderCheckBox { objectName: "playSound"; text: "Play its sound"; checked: !!flow.engine && flow.engine.audioChecked; onToggled: if (flow.engine) flow.engine.audioChecked = checked }
                        }

                        // review
                        Column {
                            width: parent.width
                            visible: flow.stepKey === "review" && !!flow.engine
                            spacing: LavenderPalette.spacing
                            Repeater {
                                model: flow.stepKey === "review" ? flow.summary() : []
                                Label {
                                    required property var modelData
                                    objectName: "summaryLine"
                                    width: parent.width
                                    wrapMode: Text.Wrap
                                    color: LavenderPalette.textPrimary
                                    text: modelData[0] + ": " + modelData[1]
                                }
                            }
                            Label {
                                objectName: "reachLine"
                                width: parent.width
                                wrapMode: Text.Wrap
                                color: LavenderPalette.caution
                                text: flow.stepKey === "review" ? flow.reachLine() : ""
                            }
                            Label { width: parent.width; wrapMode: Text.Wrap; color: LavenderPalette.textMuted; text: "? Not verified. What it can really reach is checked once it exists." }
                            Repeater {
                                model: flow.problems
                                Label {
                                    required property var modelData
                                    objectName: "problemItem"
                                    width: parent.width
                                    wrapMode: Text.Wrap
                                    color: LavenderPalette.danger
                                    text: modelData
                                }
                            }
                            Flow {
                                width: parent.width
                                spacing: LavenderPalette.spacing
                                Button {
                                    objectName: "createNow"
                                    text: "Create"
                                    enabled: !!flow.engine && flow.engine.valid && !flow.manager.creating
                                    onClicked: flow.engine.submitted(flow.engine.spec)
                                }
                                Button { objectName: "customize"; text: "Customize"; onClicked: flow.mode = "custom" }
                            }
                        }
                    }
                }

                // ---- Customize: the full form for the chosen kind ----
                Item {
                    id: customHost
                    objectName: "customPane"
                    visible: flow.mode === "custom"
                    anchors.fill: parent
                    anchors.margins: LavenderPalette.spacing

                    Button {
                        id: customBack
                        objectName: "customBack"
                        text: "Back to the steps"
                        onClicked: flow.mode = "steps"
                    }
                    Loader {
                        id: containerLoader
                        active: flow.provider === "container"
                        visible: active
                        anchors.top: customBack.bottom
                        anchors.topMargin: LavenderPalette.spacing
                        anchors.left: parent.left
                        anchors.right: parent.right
                        anchors.bottom: parent.bottom
                        sourceComponent: ScrollView {
                            id: customScroll
                            clip: true
                            contentWidth: availableWidth
                            ScrollBar.vertical.policy: ScrollBar.AlwaysOn
                            property alias form: customContainerForm
                            CreateContainerForm {
                                id: customContainerForm
                                width: customScroll.availableWidth
                                controller: flow.manager
                                scroller: customScroll.contentItem
                                busy: flow.manager.creating
                            }
                        }
                    }
                    Loader {
                        id: vmLoader
                        active: flow.provider === "vm"
                        visible: active
                        anchors.top: customBack.bottom
                        anchors.topMargin: LavenderPalette.spacing
                        anchors.left: parent.left
                        anchors.right: parent.right
                        anchors.bottom: parent.bottom
                        sourceComponent: CreateVmForm {
                            controller: flow.manager
                            busy: flow.manager.creating
                        }
                    }
                }

                // ---- Build, result and failure ----
                Column {
                    objectName: "progressPane"
                    visible: flow.mode === "progress"
                    anchors.fill: parent
                    anchors.margins: LavenderPalette.spacing
                    spacing: LavenderPalette.spacing

                    // Building.
                    Column {
                        width: parent.width
                        visible: flow.manager.creating
                        spacing: LavenderPalette.spacing
                        ProgressBar { objectName: "buildBar"; width: parent.width; indeterminate: true }
                        Label { objectName: "buildElapsed"; width: parent.width; color: LavenderPalette.textMuted; text: "Working for " + flow.clock(flow.elapsed) + ". This can take a few minutes." }
                        Label { objectName: "buildLine"; width: parent.width; wrapMode: Text.Wrap; color: LavenderPalette.textPrimary; text: flow.manager.lastResult }
                        CreationStatus { width: parent.width; visible: flow.isVm || (!!flow.creation && flow.creation.kind === "vm"); controller: flow.manager }
                        Button { objectName: "keepWorking"; text: "Keep working in the list"; onClicked: flow.closed() }
                    }

                    // Made.
                    Column {
                        width: parent.width
                        visible: !flow.manager.creating && !flow.manager.lastResultIsError && flow.manager.lastResult.length > 0
                        spacing: LavenderPalette.spacing
                        Label { objectName: "doneTitle"; width: parent.width; wrapMode: Text.Wrap; color: LavenderPalette.ok; font.bold: true; text: "Made " + flow.shownName + "." }
                        Label { objectName: "doneLine"; width: parent.width; wrapMode: Text.Wrap; color: LavenderPalette.textPrimary; text: flow.manager.lastResult }
                        Flow {
                            width: parent.width
                            spacing: LavenderPalette.spacing
                            Button { objectName: "doneBack"; text: "Back to environments"; onClicked: flow.closed() }
                            Button { objectName: "doneAnother"; text: "Create another"; onClicked: { flow.provider = ""; flow.stepIndex = 0; flow.mode = "steps" } }
                        }
                    }

                    // Failed.
                    Column {
                        width: parent.width
                        visible: !flow.manager.creating && flow.manager.lastResultIsError
                        spacing: LavenderPalette.spacing
                        Label { objectName: "failTitle"; width: parent.width; wrapMode: Text.Wrap; color: LavenderPalette.danger; font.bold: true; text: "Couldn't create " + flow.shownName + "." }
                        Label { objectName: "failReason"; width: parent.width; wrapMode: Text.Wrap; color: LavenderPalette.textPrimary; text: flow.manager.lastResult }
                        CreationStatus { width: parent.width; visible: flow.isVm || (!!flow.creation && flow.creation.kind === "vm"); controller: flow.manager }
                        Label {
                            objectName: "leftBehind"
                            width: parent.width
                            wrapMode: Text.Wrap
                            color: LavenderPalette.textMuted
                            text: (flow.creation && flow.creation.disks && flow.creation.disks.length > 0)
                                  ? "Left behind: " + flow.creation.disks.join(", ") + ". The list's Delete action can remove it."
                                  : (flow.isVm ? "Nothing was left behind that the page knows of." : "A partly made container can remain. Check the list before trying again.")
                        }
                        Flow {
                            width: parent.width
                            spacing: LavenderPalette.spacing
                            Button { objectName: "tryAgain"; text: "Try again"; onClicked: { flow.stepIndex = flow.steps.length - 1; flow.mode = "steps" } }
                            Button { objectName: "retryUnfinished"; visible: !!flow.creation && flow.creation.retryable === true; enabled: !flow.manager.creating; text: "Retry the unfinished steps"; onClicked: flow.manager.retryEnrollment() }
                            Button {
                                objectName: "copyDetails"
                                text: "Copy details"
                                onClicked: {
                                    clipboard.text = flow.manager.lastResult + (flow.manager.lastResultDetail.length > 0 ? "\n" + flow.manager.lastResultDetail : "")
                                    clipboard.selectAll()
                                    clipboard.copy()
                                }
                            }
                            Button { objectName: "failBack"; text: "Back to environments"; onClicked: flow.closed() }
                        }
                    }
                }

                // ---- Back, Next ----
                Row {
                    id: navRow
                    objectName: "navRow"
                    visible: flow.mode === "steps" && flow.stepKey !== "review"
                    anchors.left: parent.left
                    anchors.bottom: parent.bottom
                    anchors.margins: LavenderPalette.spacing
                    spacing: LavenderPalette.spacing
                    Button { objectName: "stepBack"; text: "Back"; onClicked: { if (flow.stepIndex === 0) flow.mode = "start"; else flow.stepIndex -= 1 } }
                    Button { objectName: "stepNext"; text: "Next"; enabled: flow.canAdvance(); onClicked: flow.stepIndex += 1 }
                }
                Row {
                    visible: flow.mode === "steps" && flow.stepKey === "review"
                    anchors.left: parent.left
                    anchors.bottom: parent.bottom
                    anchors.margins: LavenderPalette.spacing
                    Button { objectName: "reviewBack"; text: "Back"; onClicked: flow.stepIndex -= 1 }
                }
            }
        }
    }
}
