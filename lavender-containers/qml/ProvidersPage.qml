import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// The Providers page (tracker #1008 6.11): the environment service first, then every provider in alphabetical order, never
// ranked. With a service that has the `providers` operation (tracker #994 3.1) the list and the details are its report,
// verbatim; with an older one, the providers this window knows and what the host probe says. Enable/Disable and the
// service-user list wait for the service.
Rectangle {
    id: page
    required property var manager
    color: LavenderPalette.surface
    objectName: "providersPage"

    /// The service's own report, when it has one: records with id, name, status, isolation, capabilities, evidence, reason, setup.
    readonly property var report: manager.providers.loaded && manager.providers.supported && manager.providers.providers ? manager.providers.providers : null
    readonly property var providers: report ? [{ id: "service", title: "Environment service", kind: "" }].concat(report.map(r => Object.assign({ title: r.name, reported: true }, r))) : known
    /// The providers this manager knows, alphabetical. `caps` are the host probe's capability ids that belong to it.
    readonly property var known: [
        { id: "service", title: "Environment service", kind: "" },
        { id: "distrobox", title: "Distrobox-style containers (Podman)", kind: "INTEGRATED_CONTAINER", caps: [],
          packages: "podman, distrobox" },
        { id: "libvirt", title: "libvirt and QEMU (user session)", kind: "LIBVIRT_QEMU_SESSION",
          caps: [["LIBVIRT_SESSION", "libvirt user session"], ["QEMU_SYSTEM", "QEMU system emulator"], ["KVM_DEVICE", "Hardware virtualization (KVM)"],
                 ["OVMF_UEFI", "UEFI firmware"], ["OVMF_SECURE_BOOT", "Secure Boot firmware"], ["SWTPM", "TPM emulation"],
                 ["SPICE", "SPICE display"], ["VNC", "VNC display"], ["VIRTIOFS", "Shared folders (virtiofs)"]],
          packages: "libvirt-daemon-kvm, qemu-kvm, edk2-ovmf, swtpm, virtiofsd" },
        { id: "podman", title: "Podman (rootless)", kind: "ROOTLESS_PODMAN", caps: [], packages: "podman" }
    ]
    property string selected: "service"
    readonly property var current: providers.filter(p => p.id === selected)[0] || providers[0]

    property var counts: manager.providerSummary()
    Connections {
        target: page.manager.model
        function onModelReset() { page.counts = page.manager.providerSummary() }
        function onRowsInserted() { page.counts = page.manager.providerSummary() }
        function onRowsRemoved() { page.counts = page.manager.providerSummary() }
    }
    Component.onCompleted: { manager.loadCapabilities(); manager.loadProviders() }

    function countFor(kind) {
        for (const entry of counts) if (entry.kind === kind) return entry.count
        return 0
    }
    function cap(id) {
        const host = manager.capabilities.host
        return host ? host[id] : undefined
    }
    /// One status sentence: what the probes say, never a ranking.
    function statusFor(p) {
        if (p.id === "service") return manager.connected ? "Connected" : (manager.error.length === 0 ? "Connecting\u2026" : "Not connected")
        if (p.reported) return ({ AVAILABLE: "Available", NOT_INSTALLED: "Not installed", UNREACHABLE: "Not reachable", UNSUPPORTED_HERE: "Not available here" })[String(p.status).toUpperCase().replace(/-/g, "_")] || p.status
        if (p.id === "libvirt") {
            if (!manager.capabilities.loaded) return "Checking\u2026"
            const session = cap("LIBVIRT_SESSION")
            if (!session) return "Not reported by this version of the environment service"
            return session.status === "AVAILABLE" ? "Available" : "Not available"
        }
        return countFor(p.kind) > 0 ? "In use" : "Not reported by this version of the environment service"
    }
    function toneFor(p) {
        const s = statusFor(p)
        return s === "Available" || s === "Connected" || s === "In use" ? LavenderPalette.ok
             : s === "Not available" || s === "Not connected" || s === "Not reachable" ? LavenderPalette.danger : LavenderPalette.textMuted
    }
    function glyphFor(p) {
        const s = statusFor(p)
        return s === "Available" || s === "Connected" || s === "In use" ? "\u25cf" : s === "Not available" || s === "Not connected" || s === "Not reachable" ? "\u2715" : "\u25cb"
    }

    readonly property bool oneColumn: width < 700
    property bool showingDetails: false

    RowLayout {
        anchors.fill: parent
        anchors.margins: LavenderPalette.spacing
        spacing: LavenderPalette.spacing

        ListView {
            id: list
            objectName: "providerList"
            visible: !page.oneColumn || !page.showingDetails
            Layout.preferredWidth: page.oneColumn ? page.width : 280
            Layout.fillWidth: page.oneColumn
            Layout.fillHeight: true
            clip: true
            activeFocusOnTab: true
            model: page.providers
            currentIndex: page.providers.findIndex(p => p.id === page.selected)
            Keys.onUpPressed: { decrementCurrentIndex(); page.selected = page.providers[currentIndex].id }
            Keys.onDownPressed: { incrementCurrentIndex(); page.selected = page.providers[currentIndex].id }
            delegate: ItemDelegate {
                required property var modelData
                objectName: "providerRow"
                property string providerId: modelData.id
                width: ListView.view.width
                focusPolicy: Qt.NoFocus
                highlighted: page.selected === modelData.id
                Accessible.name: modelData.title + ", " + page.statusFor(modelData)
                onClicked: { page.selected = modelData.id; page.showingDetails = true }
                contentItem: ColumnLayout {
                    spacing: 0
                    Label { text: modelData.title; color: LavenderPalette.textPrimary; font.bold: true; elide: Text.ElideRight; Layout.fillWidth: true }
                    Label {
                        text: page.glyphFor(modelData) + " " + page.statusFor(modelData)
                        color: page.toneFor(modelData)
                        font.pixelSize: LavenderPalette.fontSizeSmall
                        elide: Text.ElideRight
                        Layout.fillWidth: true
                    }
                }
            }
        }

        Rectangle {
            visible: !page.oneColumn
            Layout.fillHeight: true
            width: 1
            color: LavenderPalette.textMuted
            opacity: 0.25
        }

        ScrollView {
            id: detailScroll
            visible: !page.oneColumn || page.showingDetails
            Layout.fillWidth: true
            Layout.fillHeight: true
            clip: true
            contentWidth: availableWidth
            ColumnLayout {
                width: detailScroll.availableWidth
                spacing: LavenderPalette.spacing

                Button {
                    visible: page.oneColumn
                    text: "Back to Providers"
                    onClicked: page.showingDetails = false
                }
                Label {
                    objectName: "providerTitle"
                    Layout.fillWidth: true
                    wrapMode: Text.Wrap
                    font.pixelSize: LavenderPalette.fontSizeTitle
                    font.bold: true
                    color: LavenderPalette.textPrimary
                    text: page.current.title
                }
                Label {
                    objectName: "providerStatus"
                    Layout.fillWidth: true
                    wrapMode: Text.Wrap
                    color: page.toneFor(page.current)
                    text: page.glyphFor(page.current) + " " + page.statusFor(page.current)
                }

                // The environment service: how this manager reaches it and what it last said.
                Repeater {
                    model: page.selected === "service" ? [
                        ["Socket", page.manager.socketPath.length > 0 ? page.manager.socketPath : "The default socket in the session's runtime folder"],
                        ["Protocol", "2"],
                        ["Providers report", !page.manager.providers.loaded ? "Asking\u2026" : page.manager.providers.supported ? (page.manager.providers.error ? page.manager.providers.error : "Supported") : "Not available with this version of the environment service"],
                        ["This manager's access", "Not reported by this version of the environment service"],
                        ["Last error", page.manager.error.length > 0 ? page.manager.error : "None"]
                    ] : []
                    Label {
                        required property var modelData
                        objectName: "serviceLine"
                        Layout.fillWidth: true
                        wrapMode: Text.Wrap
                        color: LavenderPalette.textPrimary
                        text: modelData[0] + ": " + modelData[1]
                    }
                }

                Label {
                    objectName: "providerCount"
                    visible: page.selected !== "service"
                    Layout.fillWidth: true
                    color: LavenderPalette.textPrimary
                    readonly property int n: page.current.reported ? page.current.environments : page.countFor(page.current.kind)
                    text: n + (n === 1 ? " environment" : " environments")
                }

                // From the service's report: version, what it is built on, its isolation word, why it is not available,
                // what it can do here, and the probe lines behind the status, verbatim.
                Repeater {
                    model: page.current.reported ? [
                        ["Version", page.current.version || "Not reported"],
                        ["Built on", page.current.backing || ""],
                        ["Its environments are", page.current.isolation || ""],
                        ["Why", page.current.reason || ""],
                        ["How to set it up", page.current.setup ? page.current.setup + " (the manager never installs anything itself)" : ""]
                    ].filter(l => l[1].length > 0) : []
                    Label {
                        required property var modelData
                        objectName: "reportLine"
                        Layout.fillWidth: true
                        wrapMode: Text.Wrap
                        textFormat: Text.PlainText
                        color: LavenderPalette.textPrimary
                        text: modelData[0] + ": " + modelData[1]
                    }
                }
                Label {
                    visible: page.current.reported === true && (page.current.capabilities || []).length > 0
                    text: "What it can do here"
                    font.bold: true
                    color: LavenderPalette.textPrimary
                }
                Repeater {
                    model: page.current.reported ? (page.current.capabilities || []) : []
                    Label {
                        required property var modelData
                        objectName: "reportCapability"
                        Layout.fillWidth: true
                        wrapMode: Text.Wrap
                        textFormat: Text.PlainText
                        color: LavenderPalette.textPrimary
                        text: "\u2713 " + modelData
                    }
                }
                Label {
                    visible: page.current.reported === true && (page.current.evidence || []).length > 0
                    text: "What the service checked"
                    font.bold: true
                    color: LavenderPalette.textPrimary
                }
                Repeater {
                    model: page.current.reported ? (page.current.evidence || []) : []
                    Label {
                        required property var modelData
                        objectName: "reportEvidence"
                        Layout.fillWidth: true
                        wrapMode: Text.WrapAnywhere
                        textFormat: Text.PlainText
                        font.family: "monospace"
                        color: LavenderPalette.textMuted
                        text: modelData
                    }
                }

                Label {
                    visible: page.selected !== "service" && !!page.current.caps && page.current.caps.length > 0
                    text: "What this computer offers"
                    font.bold: true
                    color: LavenderPalette.textPrimary
                }
                Repeater {
                    model: page.selected !== "service" && page.current.caps ? page.current.caps : []
                    Label {
                        required property var modelData
                        readonly property var c: page.cap(modelData[0])
                        objectName: "providerCapability"
                        Layout.fillWidth: true
                        wrapMode: Text.Wrap
                        color: c && c.status === "AVAILABLE" ? LavenderPalette.ok : LavenderPalette.textMuted
                        text: (c ? (c.status === "AVAILABLE" ? "\u2713 " + modelData[1] + ": yes" : "\u2715 " + modelData[1] + ": no") : "\u25cb " + modelData[1] + ": not reported")
                              + (c && c.detail ? " (" + c.detail + ")" : "")
                    }
                }
                Label {
                    objectName: "probeError"
                    visible: page.selected === "libvirt" && (!!page.manager.capabilities.hostError || !!page.manager.capabilities.libvirtError)
                    Layout.fillWidth: true
                    wrapMode: Text.Wrap
                    color: LavenderPalette.caution
                    text: "The probe says: " + [page.manager.capabilities.hostError, page.manager.capabilities.libvirtError].filter(t => !!t).join(" ")
                }
                Label {
                    objectName: "providerPackages"
                    visible: page.selected !== "service" && !page.current.reported
                    Layout.fillWidth: true
                    wrapMode: Text.Wrap
                    color: LavenderPalette.textMuted
                    text: "Packages it uses: " + (page.current.packages || "") + ". The manager never installs anything itself."
                }
                Label {
                    visible: page.selected !== "service"
                    Layout.fillWidth: true
                    wrapMode: Text.Wrap
                    color: LavenderPalette.textMuted
                    text: "Turning a provider off and on waits for the environment service to support it."
                }
                RowLayout {
                    Button {
                        objectName: "providerRecheck"
                        text: "Recheck"
                        onClicked: { if (page.selected === "service") page.manager.refresh(); else { page.manager.loadCapabilities(); page.manager.loadProviders() } }
                    }
                }
            }
        }
    }
}
