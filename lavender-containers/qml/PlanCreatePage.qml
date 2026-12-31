import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import com.oniimediaworks.rainbow.ui as RUi

// Create as a decision flow (tracker #1016 section 3). The questions, what each answer implies, which provider fits, the sizes and
// every message come from the shared plan model; this page only shows them and collects answers. Simple asks one open question at
// a time; Intermediate shows every question with what was worked out and why; Advanced also picks the provider and sizes by hand.
// All three make the same plan, checked the same way, and nothing is made until Create on the review.
Rectangle {
    id: flow

    required property var manager
    /// "simple", "intermediate" or "advanced"; the manager's setting unless a host overrides it.
    property string uiMode: manager.uiMode
    property bool compact: width < 520
    /// An image to start from (Templates and images).
    property string initialImage: ""
    property bool direct: false
    property bool directAllowed: false
    property bool directDetails: false
    readonly property var availableProviders: (manager.providers.providers || []).filter(p => String(p.status).toUpperCase() === "AVAILABLE" && manager.planProviders().some(known => known.id === p.id))
    readonly property var selectedDescriptor: manager.planProviders().find(p => p.id === chosenProvider) || ({})

    /// Other providers of the chosen one's kind that are available and meet every answer as it stands.
    readonly property var alternativeProviders: {
        const fitting = (plan.candidates || []).filter(c => c.fits && c.provider !== chosenProvider).map(c => c.provider)
        return availableProviders.filter(p => fitting.includes(p.id) && selectedDescriptor.family && (manager.planProviders().find(d => d.id === p.id) || {}).family === selectedDescriptor.family)
                                 .map(p => ({ id: p.id, name: (manager.planProviders().find(d => d.id === p.id) || {}).name || p.name }))
    }
    readonly property var osProviders: manager.planProviders().filter(p => p.workloads.includes("operating-system"))
    readonly property bool linuxVm: isVm && (requirement("os") || {}).value === "linux"
    readonly property bool seedAvailable: ((manager.capabilities.host || {}).SEED_ISO || {}).status === "AVAILABLE"
    /// A camera or USB device is attached only when asked for and chosen here from the nodes the service listed just now.
    readonly property var askedDevices: (requirement("devices") || {}).value || []
    readonly property bool asksCamera: askedDevices.indexOf("camera") >= 0
    readonly property bool asksUsb: askedDevices.indexOf("usb") >= 0
    readonly property var videoNodes: manager.capabilities.videoNodes || []
    readonly property var usbNodes: manager.capabilities.usbNodes || []
    /// A virtual machine can be given a camera only as the USB device the service mapped its video node to; the others are
    /// listed with the service's reason and cannot be chosen, so nothing is offered that creation would then refuse.
    readonly property var cameraRoutes: manager.capabilities.cameraRoutes || []
    readonly property var cameraNodes: isVm ? cameraRoutes.filter(r => r.usbNode).map(r => r.videoNode) : videoNodes
    readonly property var unusableCameras: isVm ? cameraRoutes.filter(r => !r.usbNode) : []
    function cameraRoute(node) { return cameraRoutes.find(r => r.videoNode === node) || {} }
    readonly property bool wholeOs: (requirement("workload") || {}).value === "operating-system"
    readonly property bool displayConflict: wholeOs && (requirement("display") || {}).value === "app-window"
        && osProviders.length > 0 && !osProviders.some(p => p.display.includes("app-window"))
    /// Every provider that could run what was asked (the workload and system), available or not, so each one's real status shows.
    readonly property var relevantProviders: {
        const workload = (requirement("workload") || {}).value
        const system = (requirement("os") || {}).value
        return manager.planProviders().filter(p => (!workload || p.workloads.includes(workload)) && (!system || p.os.includes(system)))
    }
    function providerStatus(provider) {
        const report = manager.providers
        if (!report.loaded) return "Checking providers…"
        const row = (report.providers || []).find(p => p.id === provider.id)
        if (!row) return provider.name + " — " + (report.error || "The service did not report this provider.")
        return row.name + " — " + (row.reason || (String(row.status).toUpperCase() === "AVAILABLE" ? "Available" : row.status))
    }

    signal closed()
    /// Advanced: open the full container or VM form instead.
    signal fullFormRequested()
    signal settingsRequested()

    // What the person said so far. Everything else is worked out by the plan.
    property var answers: ({})
    property string chosenProvider: ""
    /// Optional kind chosen at the start. Provider selection still follows the live capability report.
    property string requestedFamily: ""
    readonly property var families: {
        const ids = []
        for (const p of manager.planProviders()) if (!ids.includes(p.family)) ids.push(p.family)
        return ids
    }
    function familyLabel(id) { return id === "vm" ? "Virtual machine" : id === "container" ? "Container" : "Automatic" }
    function chooseFamily(id) {
        requestedFamily = id
        chosenProvider = ""
        sizes = null
        preset = ""
        createError = ""
    }
    property string preset: ""
    /// Explicit sizes, or null for the preset.
    property var sizes: null
    property bool linked: true
    property string createError: ""
    /// The multi-answer question being filled in Simple, before Next.
    property var pendingDevices: []

    readonly property var questions: manager.planQuestions()
    readonly property var request: ({ answers: answers, provider: chosenProvider, family: requestedFamily, preset: preset, resources: sizes, name: nameField.text })
    readonly property var plan: { manager.providers; manager.capabilities; return manager.plan(request) }
    readonly property var visible_: plan.visible ? plan.visible[uiMode] || [] : []
    readonly property bool simple: uiMode === "simple"
    readonly property bool advanced: uiMode === "advanced"
    /// Simple shows the first open question; the review comes once nothing is open.
    readonly property string currentQuestion: simple ? (visible_.length > 0 ? visible_[0] : "") : ""
    readonly property bool reviewing: direct ? chosenProvider.length > 0 : plan.status === "ready" || plan.status === "invalid" || (!simple && plan.provider.length > 0)
    readonly property bool isVm: plan.family === "vm"

    color: LavenderPalette.surface
    objectName: "planCreatePage"

    Component.onCompleted: {
        if (initialImage.length > 0 && !direct) requestedFamily = "container"
        manager.loadProviders()
        manager.loadCapabilities()
        manager.loadLocalImages()
    }

    function chooseDirect(providerId) {
        chosenProvider = providerId
        requestedFamily = ""
        answers = manager.directCreationAnswers(providerId)
        sizes = null
        preset = ""
        createError = ""
    }
    function choicesFor(q) {
        if (!q) return []
        const descriptors = manager.planProviders().filter(p => !requestedFamily || p.family === requestedFamily)
        if (q.key === "workload") return q.choices.filter(c => descriptors.some(p => p.workloads.includes(c.id)
            && (c.implies || []).every(i => {
                const supported = p[i.key]
                if (!supported || typeof supported.includes !== "function") return true
                return typeof i.value === "string" ? supported.includes(i.value) : Array.from(i.value || []).every(v => supported.includes(v))
            })))
        if (q.key === "os") {
            const workload = (requirement("workload") || {}).value
            return q.choices.filter(c => descriptors.some(p => (!workload || p.workloads.includes(workload)) && p.os.includes(c.id)))
        }
        return q.choices
    }
    function question(id) {
        for (const q of questions) if (q.id === id) return q
        return null
    }
    function choiceLabel(q, id) {
        for (const c of q.choices) if (c.id === id) return c.label
        return id
    }
    function setAnswer(key, value) {
        const next = Object.assign({}, answers)
        next[key] = value
        answers = next
        createError = ""
    }
    function clearAnswer(key) {
        const next = Object.assign({}, answers)
        delete next[key]
        answers = next
    }
    function requirement(key) { return plan.requirements ? plan.requirements[key] : undefined }
    function message(list) { return (list || []).map(m => m.text) }
    /// Sizes for the sliders: the explicit ones, or the plan's current resources.
    function currentSizes() { return sizes ? sizes : plan.resources }
    function setSize(key, value) {
        const base = currentSizes()
        const next = { cpu: base.cpu, memoryMiB: base.memoryMiB, diskGiB: base.diskGiB }
        if (linked && base[key] > 0) {
            // One overall size: every value moves by the same factor.
            const factor = value / base[key]
            next.cpu = Math.max(1, Math.round(base.cpu * factor))
            next.memoryMiB = Math.max(256, Math.round(base.memoryMiB * factor / 256) * 256)
            next.diskGiB = Math.max(1, Math.round(base.diskGiB * factor))
        }
        next[key] = value
        sizes = next
    }
    function create() {
        const folders = foldersArea.text.split("\n").map(l => l.trim()).filter(l => l.length > 0)
            .map(p => ({ path: p, readOnly: (requirement("files") || {}).value !== "chosen-write" }))
        // Only the video node is sent: the service's own probe, not this page, says which USB device it belongs to.
        createError = manager.createFromPlan(request, { name: nameField.text, image: imageField.text, installer: installerField.text, folders: folders,
            videoNode: asksCamera && cameraChoice.currentIndex > 0 ? cameraChoice.currentText : "",
            usbNode: asksUsb && usbChoice.currentIndex > 0 ? usbChoice.currentText : "",
            initializeShares: initializeShares.visible && initializeShares.checked,
            installGuestAgent: installAgent.visible && installAgent.checked, acceptUnverifiedImage: acceptImage.visible && acceptImage.checked })
        if (createError.length === 0) closed()
    }

    ColumnLayout {
        anchors.fill: parent
        spacing: 0

        RowLayout {
            Layout.fillWidth: true
            Layout.margins: LavenderPalette.spacing
            ToolButton { objectName: "planBack"; icon.name: "go-previous"; text: "Back"; display: AbstractButton.IconOnly; onClicked: flow.closed() }
            Label {
                objectName: "planTitle"
                Layout.fillWidth: true
                font.pixelSize: LavenderPalette.fontSizeTitle
                font.bold: true
                color: LavenderPalette.textPrimary
                text: "New environment"
            }
            Button {
                objectName: "directSetupSwitch"
                visible: flow.directAllowed && !flow.direct
                text: "Direct setup"
                flat: true
                onClicked: { if (!flow.chosenProvider && flow.plan.status === "ready") flow.chosenProvider = flow.plan.provider; flow.direct = true }
            }
            Button {
                objectName: "planStartOver"
                visible: !flow.direct && Object.keys(flow.answers).length > 0
                text: "Start over"
                flat: true
                onClicked: { flow.answers = ({}); flow.chooseFamily("") }
            }
        }

        ScrollView {
            id: scroller
            Layout.fillWidth: true
            Layout.fillHeight: true
            contentWidth: availableWidth

            GridLayout {
                width: flow.direct ? Math.min(scroller.availableWidth, 1040) : scroller.availableWidth
                x: Math.max(0, (scroller.availableWidth - width) / 2)
                columns: flow.direct && width >= 780 ? 2 : 1
                rowSpacing: LavenderPalette.spacingLarge
                columnSpacing: LavenderPalette.spacingLarge

                ColumnLayout {
                    objectName: "familyChooser"
                    visible: !flow.direct
                    Layout.fillWidth: true
                    Layout.margins: LavenderPalette.spacingLarge
                    spacing: LavenderPalette.spacing
                    Label {
                        text: "Start with"
                        font.bold: true
                        color: LavenderPalette.textPrimary
                    }
                    Flow {
                        Layout.fillWidth: true
                        spacing: 6
                        Repeater {
                            model: [""].concat(flow.families)
                            Button {
                                required property var modelData
                                objectName: "family_" + (modelData || "auto")
                                text: flow.familyLabel(modelData)
                                checkable: true
                                checked: flow.requestedFamily === modelData
                                onClicked: flow.chooseFamily(modelData)
                            }
                        }
                    }
                    Label {
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                        color: LavenderPalette.textMuted
                        text: flow.requestedFamily === "vm" ? "A virtual machine has its own operating system and kernel."
                            : flow.requestedFamily === "container" ? "A container shares this computer's kernel. The planner chooses a provider that fits your answers."
                            : "Let the planner choose a kind and provider from what this computer can run."
                    }
                }

                ColumnLayout {
                    objectName: "directSetup"
                    visible: flow.direct
                    Layout.fillWidth: true
                    Layout.preferredWidth: flow.direct ? 260 : -1
                    Layout.alignment: Qt.AlignTop
                    Layout.margins: LavenderPalette.spacingLarge
                    Label { text: "Environment type"; font.bold: true; color: LavenderPalette.textPrimary }
                    ListView {
                        objectName: "directProvider"
                        Layout.fillWidth: true
                        Layout.preferredHeight: contentHeight
                        interactive: false
                        spacing: 2
                        model: flow.availableProviders
                        delegate: ItemDelegate {
                            id: providerChoice
                            required property var modelData
                            objectName: "directProviderRow"
                            property string providerId: modelData.id
                            width: ListView.view.width
                            text: modelData.name
                            highlighted: modelData.id === flow.chosenProvider
                            Accessible.name: modelData.name + ", " + modelData.isolation
                            contentItem: ColumnLayout {
                                spacing: 1
                                Label { Layout.fillWidth: true; text: providerChoice.modelData.name; font.bold: true; color: providerChoice.highlighted ? LavenderPalette.textOnAccent : LavenderPalette.textPrimary; elide: Text.ElideRight }
                                Label { Layout.fillWidth: true; text: providerChoice.modelData.isolation; color: providerChoice.highlighted ? LavenderPalette.textOnAccent : LavenderPalette.textMuted; elide: Text.ElideRight }
                            }
                            onClicked: if (!highlighted) flow.chooseDirect(providerId)
                        }
                    }
                    Label {
                        objectName: "distroboxStatus"
                        readonly property var box: flow.manager.planProviders().find(p => p.id === "distrobox")
                        visible: !!box && flow.manager.providers.loaded === true && !flow.availableProviders.some(p => p.id === box.id)
                        Layout.fillWidth: true
                        textFormat: Text.PlainText
                        wrapMode: Text.Wrap
                        color: LavenderPalette.textMuted
                        text: box ? flow.providerStatus(box) : ""
                    }
                    Label {
                        visible: flow.availableProviders.length === 0
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                        color: LavenderPalette.textMuted
                        text: flow.manager.providers.loaded ? "No available provider reported. Check Settings → Providers." : "Checking available providers…"
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        Button { text: "Refresh providers"; onClicked: flow.manager.loadProviders() }
                        Button {
                            objectName: "guidedSetup"
                            text: "Guided setup"
                            flat: true
                            onClicked: { flow.direct = false; flow.chosenProvider = ""; flow.requestedFamily = "" }
                        }
                    }
                }

                // Simple: what was answered, each one changeable.
                Flow {
                    Layout.fillWidth: true
                    Layout.leftMargin: LavenderPalette.spacingLarge
                    Layout.rightMargin: LavenderPalette.spacingLarge
                    visible: !flow.direct && flow.simple && Object.keys(flow.answers).length > 0
                    spacing: 4
                    Repeater {
                        model: flow.questions.filter(q => flow.answers[q.key] !== undefined)
                        Button {
                            required property var modelData
                            objectName: "answered_" + modelData.key
                            flat: true
                            font.pixelSize: LavenderPalette.fontSizeSmall
                            readonly property var value: flow.answers[modelData.key]
                            text: Array.isArray(value) ? (value.length === 0 ? "No devices" : value.map(v => flow.choiceLabel(modelData, v)).join(", "))
                                                       : flow.choiceLabel(modelData, value)
                            ToolTip.visible: hovered
                            ToolTip.text: modelData.text + " Click to change."
                            onClicked: flow.clearAnswer(modelData.key)
                        }
                    }
                }

                // Simple: one open question at a time.
                ColumnLayout {
                    objectName: "simpleQuestion"
                    Layout.fillWidth: true
                    Layout.margins: LavenderPalette.spacingLarge
                    visible: !flow.direct && flow.simple && flow.currentQuestion.length > 0 && flow.currentQuestion !== "provider"
                    readonly property var q: flow.question(flow.currentQuestion)
                    Label {
                        objectName: "questionText"
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                        font.pixelSize: LavenderPalette.fontSizeTitle
                        color: LavenderPalette.textPrimary
                        text: parent.q ? parent.q.text : ""
                    }
                    Repeater {
                        model: flow.choicesFor(parent.q)
                        delegate: Loader {
                            required property var modelData
                            Layout.fillWidth: true
                            readonly property var q: parent.q
                            sourceComponent: q && q.multi ? multiChoice : singleChoice
                            property var choice: modelData
                        }
                    }
                    Button {
                        objectName: "questionNext"
                        visible: !!parent.q && parent.q.multi
                        text: flow.pendingDevices.length === 0 ? "None of these" : "Next"
                        onClicked: { flow.setAnswer(parent.q.key, flow.pendingDevices); flow.pendingDevices = [] }
                    }
                }

                // Intermediate and Advanced: every question, with what was worked out and why.
                Repeater {
                    model: flow.direct || flow.simple ? [] : flow.visible_.filter(id => id !== "provider")
                    ColumnLayout {
                        id: row
                        required property var modelData
                        objectName: "questionRow_" + modelData
                        Layout.fillWidth: true
                        Layout.leftMargin: LavenderPalette.spacingLarge
                        Layout.rightMargin: LavenderPalette.spacingLarge
                        readonly property var q: flow.question(modelData)
                        readonly property var req: q ? flow.requirement(q.key) : undefined
                        spacing: 2
                        Label { Layout.fillWidth: true; wrapMode: Text.WordWrap; color: LavenderPalette.textPrimary; text: row.q ? row.q.text : "" }
                        RUi.ComboBox {
                            objectName: "questionBox_" + (row.q ? row.q.key : "")
                            visible: !!row.q && !row.q.multi
                            Layout.fillWidth: true
                            model: row.q ? [row.req ? "" : "Choose…"].filter(s => s.length > 0).concat(flow.choicesFor(row.q).map(c => c.label)) : []
                            currentIndex: {
                                if (!row.q || !row.req) return 0
                                for (let i = 0; i < flow.choicesFor(row.q).length; ++i) if (flow.choicesFor(row.q)[i] && flow.choicesFor(row.q)[i].id === row.req.value) return i
                                return 0
                            }
                            onActivated: index => {
                                const offset = row.req ? 0 : 1
                                if (index - offset >= 0) flow.setAnswer(row.q.key, flow.choicesFor(row.q)[index - offset].id)
                            }
                        }
                        Flow {
                            visible: !!row.q && row.q.multi
                            Layout.fillWidth: true
                            Repeater {
                                model: row.q && row.q.multi ? row.q.choices : []
                                RUi.CheckBox {
                                    required property var modelData
                                    objectName: "deviceBox_" + modelData.id
                                    text: modelData.label
                                    checked: !!row.req && row.req.value.indexOf(modelData.id) >= 0
                                    onToggled: {
                                        const current = row.req ? row.req.value.slice() : []
                                        const at = current.indexOf(modelData.id)
                                        if (checked && at < 0) current.push(modelData.id)
                                        if (!checked && at >= 0) current.splice(at, 1)
                                        flow.setAnswer(row.q.key, current)
                                    }
                                }
                            }
                        }
                        Label {
                            objectName: "inferredReason"
                            visible: !!row.req && row.req.origin === "inferred"
                            Layout.fillWidth: true
                            wrapMode: Text.WordWrap
                            color: LavenderPalette.textMuted
                            font.pixelSize: LavenderPalette.fontSizeSmall
                            text: row.req && row.req.reason ? "Worked out: " + row.req.reason : ""
                        }
                    }
                }

                // A conflict: what clashes, and the answers that would resolve it. Nothing weaker is picked behind the person's back.
                Rectangle {
                    objectName: "conflictBox"
                    visible: !flow.direct && flow.plan.status === "conflict"
                    Layout.fillWidth: true
                    Layout.margins: LavenderPalette.spacingLarge
                    implicitHeight: conflictColumn.implicitHeight + 2 * LavenderPalette.spacing
                    radius: LavenderPalette.radius
                    color: LavenderPalette.surfaceRaised
                    border.color: LavenderPalette.caution
                    ColumnLayout {
                        id: conflictColumn
                        anchors.fill: parent
                        anchors.margins: LavenderPalette.spacing
                        Label {
                            objectName: "conflictText"
                            Layout.fillWidth: true
                            wrapMode: Text.WordWrap
                            color: LavenderPalette.textPrimary
                            text: flow.plan.conflict ? flow.plan.conflict.problem.text : ""
                        }
                        // Which providers could do what was asked, and what each reports here, so a provider that is only
                        // "detected" is never mistaken for one that can run this.
                        Label {
                            objectName: "osProviderStatus"
                            visible: flow.relevantProviders.length > 0
                            Layout.fillWidth: true
                            color: LavenderPalette.textMuted
                            textFormat: Text.PlainText
                            wrapMode: Text.Wrap
                            text: visible ? flow.relevantProviders.map(p => flow.providerStatus(p)).join("\n") : ""
                        }
                        // Every answer the nearest provider cannot meet, each with its own way out. Nothing is changed until one is picked.
                        Repeater {
                            model: flow.plan.conflict && flow.plan.conflict.choices ? flow.plan.conflict.choices : []
                            ColumnLayout {
                                id: blocker
                                required property var modelData
                                objectName: "conflictBlocker_" + modelData.key
                                Layout.fillWidth: true
                                spacing: 4
                                Label {
                                    objectName: "blockerReason_" + blocker.modelData.key
                                    Layout.fillWidth: true
                                    wrapMode: Text.WordWrap
                                    color: LavenderPalette.textPrimary
                                    textFormat: Text.PlainText
                                    text: blocker.modelData.reasons.map(r => r.text).join(" ")
                                          + (blocker.modelData.key === "display" && flow.wholeOs && flow.displayConflict
                                             ? " A whole operating system shows its own desktop; it cannot show individual app windows on this desktop. Changing the display keeps your trust choice." : "")
                                }
                                Label {
                                    objectName: "blockerNoAlternative_" + blocker.modelData.key
                                    visible: blocker.modelData.alternatives.length === 0
                                    Layout.fillWidth: true
                                    wrapMode: Text.WordWrap
                                    color: LavenderPalette.textMuted
                                    font.pixelSize: LavenderPalette.fontSizeSmall
                                    text: blocker.modelData.key === "workload" || blocker.modelData.key === "os"
                                          ? "This is what you asked to run, so it is not offered as something to change."
                                          : "Nothing else is available for this question here."
                                }
                                Flow {
                                    Layout.fillWidth: true
                                    spacing: 4
                                    Repeater {
                                        model: blocker.modelData.alternatives
                                        Button {
                                            required property var modelData
                                            objectName: "alternative_" + modelData.key + "_" + (Array.isArray(modelData.value) ? "without" : modelData.value)
                                            text: modelData.label
                                            onClicked: flow.setAnswer(modelData.key, modelData.value)
                                        }
                                    }
                                }
                            }
                        }
                        Button {
                            objectName: "useFullDesktop"
                            visible: flow.displayConflict && !!flow.plan.conflict && !flow.plan.conflict.resolutions.some(r => r.key === "display" && r.value === "full-desktop")
                                     && !(flow.plan.conflict.choices || []).some(c => c.alternatives.some(a => a.key === "display" && a.value === "full-desktop"))
                            text: "Use its own full desktop"
                            onClicked: flow.setAnswer("display", "full-desktop")
                        }
                        Button {
                            visible: flow.wholeOs
                            text: "Refresh providers"
                            onClicked: flow.manager.loadProviders()
                        }
                        Label {
                            Layout.fillWidth: true
                            wrapMode: Text.WordWrap
                            color: LavenderPalette.textMuted
                            font.pixelSize: LavenderPalette.fontSizeSmall
                            visible: !!flow.plan.conflict && flow.plan.conflict.resolutions.length > 0
                            text: "Changing just one of these would be enough on its own:"
                        }
                        Flow {
                            Layout.fillWidth: true
                            spacing: 4
                            Repeater {
                                model: flow.plan.conflict ? flow.plan.conflict.resolutions : []
                                Button {
                                    required property var modelData
                                    objectName: "resolution_" + modelData.key + "_" + (Array.isArray(modelData.value) ? "without" : modelData.value)
                                    text: modelData.label
                                    onClicked: flow.setAnswer(modelData.key, modelData.value)
                                }
                            }
                        }
                    }
                }

                HostStackCheck {
                    id: hostStack
                    objectName: "hostStackCheck"
                    Layout.fillWidth: true
                    manager: flow.manager
                    plan: flow.plan
                    requestedFamily: flow.requestedFamily || ((flow.manager.planProviders().find(p => p.id === ((flow.plan.conflict || {}).closest || "")) || {}).family || "")
                    seed: initializeShares.checked || installAgent.checked
                    shown: flow.reviewing || flow.plan.status === "conflict" || flow.plan.status === "invalid"
                }

                // The review: what it will be, how big, its base and name, every warning. Create is the only button that makes anything.
                ColumnLayout {
                    objectName: "planReview"
                    visible: flow.reviewing && flow.plan.status !== "conflict"
                    Layout.fillWidth: true
                    Layout.preferredWidth: flow.direct ? 600 : -1
                    Layout.alignment: Qt.AlignTop
                    Layout.margins: LavenderPalette.spacingLarge
                    spacing: LavenderPalette.spacing

                    Label {
                        objectName: "planSummary"
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                        font.bold: true
                        color: LavenderPalette.textPrimary
                        text: flow.plan.provider.length === 0 ? "" : flow.direct ? (flow.selectedDescriptor.isolationLabel || "") : (flow.simple
                              ? "A " + (flow.plan.isolation === "separate-computer" ? "separate computer" : flow.plan.isolation === "contained" ? "contained environment" : "integrated environment")
                                + (flow.isVm ? ": a virtual machine with its own system." : ": it runs on this computer's system, kept apart as its isolation says.")
                              : flow.plan.providerName + ", " + (flow.plan.isolation === "separate-computer" ? "Separate computer" : flow.plan.isolation === "contained" ? "Contained" : "Integrated"))
                    }
                    Label {
                        objectName: "planReason"
                        visible: !flow.direct && !flow.simple
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                        color: LavenderPalette.textMuted
                        text: flow.plan.reason || ""
                    }

                    // Advanced: the provider by hand, each with whether it works and why not.
                    RUi.ComboBox {
                        id: providerBox
                        objectName: "providerBox"
                        visible: !flow.direct && flow.advanced
                        Layout.fillWidth: true
                        readonly property var options: [{ id: "", text: "Pick for me" }].concat((flow.plan.candidates || [])
                            .filter(c => !flow.requestedFamily || (flow.manager.planProviders().find(p => p.id === c.provider) || {}).family === flow.requestedFamily).map(c => {
                            const name = flow.manager.planProviders().filter(p => p.id === c.provider).map(p => p.name)[0] || c.provider
                            return { id: c.provider, text: name + (c.fits ? "" : " (" + (c.reasons.length > 0 ? c.reasons[0].text : "does not fit") + ")") }
                        }))
                        model: options.map(o => o.text)
                        currentIndex: Math.max(0, options.findIndex(o => o.id === flow.chosenProvider))
                        onActivated: index => flow.chosenProvider = options[index].id
                    }

                    Label {
                        visible: flow.direct && flow.chosenProvider.length > 0
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                        text: flow.plan.isolation === "integrated" ? "Shares your home, devices and host network." : "Private files · Internet access"
                        color: LavenderPalette.textMuted
                    }
                    RUi.ComboBox {
                        objectName: "directGuestOs"
                        visible: flow.direct && flow.isVm
                        Layout.fillWidth: true
                        readonly property var osChoices: (flow.question("q.os") || {choices: []}).choices.filter(c => (flow.selectedDescriptor.os || []).indexOf(c.id) >= 0)
                        model: osChoices.map(c => c.label)
                        currentIndex: Math.max(0, osChoices.findIndex(c => c.id === (flow.requirement("os") || {}).value))
                        onActivated: index => { flow.setAnswer("os", osChoices[index].id); flow.sizes = null; flow.preset = "" }
                    }
                    Label { color: LavenderPalette.textPrimary; text: "Name" }
                    TextField {
                        id: nameField
                        objectName: "planName"
                        Layout.fillWidth: true
                        placeholderText: "For example: tools"
                    }

                    RUi.CheckBox {
                        id: acceptImage
                        objectName: "acceptDistroboxImage"
                        visible: flow.plan.create === "distrobox-create" || flow.plan.create === "integrated-create"
                        onVisibleChanged: if (!visible) checked = false
                        text: "Allow this image without a verified signature"
                        enabled: imageField.text.trim().length > 0
                    }
                    // The base: an image for a container, an installer for a virtual machine.
                    Label { visible: !flow.isVm && flow.plan.create !== ""; color: LavenderPalette.textPrimary; text: "Start from" }
                    RowLayout {
                        visible: !flow.isVm && flow.plan.create !== ""
                        Layout.fillWidth: true
                        TextField {
                            id: imageField
                            objectName: "planImage"
                            Layout.fillWidth: true
                            // The exact selected local image, or an image reference entered by the person.
                            onTextChanged: acceptImage.checked = false
                            text: flow.initialImage
                            placeholderText: "An image, such as registry.fedoraproject.org/fedora-toolbox:44"
                        }
                        ToolButton { icon.name: "view-refresh"; text: "Refresh local images"; display: AbstractButton.IconOnly; onClicked: flow.manager.loadLocalImages(); ToolTip.visible: hovered; ToolTip.text: text }
                    }
                    ColumnLayout {
                        visible: !flow.isVm && flow.plan.create !== "" && flow.manager.localImages.length > 0
                        Layout.fillWidth: true
                        Label { text: "Available locally"; font.bold: true; color: LavenderPalette.textPrimary }
                        TextField { id: imageSearch; objectName: "localImageSearch"; Layout.fillWidth: true; placeholderText: "Search local images" }
                        ListView {
                            id: localImageList
                            objectName: "planLocalImages"
                            Layout.fillWidth: true
                            Layout.preferredHeight: Math.min(contentHeight, 230)
                            clip: true
                            spacing: 2
                            model: flow.manager.localImages.filter(i => i.reference.toLowerCase().indexOf(imageSearch.text.trim().toLowerCase()) >= 0)
                            delegate: ItemDelegate {
                                id: localChoice
                                required property var modelData
                                width: ListView.view.width
                                objectName: "planLocalImage"
                                text: modelData.reference
                                highlighted: imageField.text === modelData.reference
                                contentItem: RowLayout {
                                    Label { Layout.fillWidth: true; text: modelData.reference; elide: Text.ElideMiddle; color: localChoice.highlighted ? LavenderPalette.textOnAccent : LavenderPalette.textPrimary }
                                    Label { visible: modelData.size > 0; text: Math.round(modelData.size / 1048576) + " MiB"; color: localChoice.highlighted ? LavenderPalette.textOnAccent : LavenderPalette.textMuted }
                                }
                                onClicked: imageField.text = modelData.reference
                            }
                            ScrollBar.vertical: ScrollBar { policy: ScrollBar.AsNeeded }
                        }
                        Label { visible: localImageList.count === 0; text: "No matching local images"; color: LavenderPalette.textMuted }
                    }
                    Label { visible: flow.isVm; color: LavenderPalette.textPrimary; text: "Installer image (optional)" }
                    RowLayout {
                        visible: flow.isVm
                        Layout.fillWidth: true
                        TextField {
                            id: installerField
                            onTextChanged: { initializeShares.checked = false; installAgent.checked = false }
                            objectName: "planInstaller"
                            Layout.fillWidth: true
                            placeholderText: "Choose an ISO or type its path"
                        }
                        Button {
                            objectName: "planBrowseIso"
                            text: "Browse"
                            onClicked: {
                                isoPicker.source = "qrc:/Lavender/Containers/IsoPicker.qml"
                                isoPicker.active = true
                                if (isoPicker.item) isoPicker.item.chosen.connect(path => { installerField.text = path; isoPicker.active = false })
                            }
                        }
                    }
                    Loader { id: isoPicker; active: false }
                    Label {
                        Layout.fillWidth: true
                        wrapMode: Text.Wrap
                        visible: flow.isVm && (flow.requirement("persistence") || {}).value === "discard"
                        text: "Powering off discards all guest disk writes, including an installation. Use live media. Changes to shared host folders persist."
                        color: LavenderPalette.caution
                    }
                    Label {
                        Layout.fillWidth: true
                        wrapMode: Text.Wrap
                        visible: flow.linuxVm
                        text: flow.seedAvailable ? "First boot requires a Linux guest that reads NoCloud media. A standard installer may ignore these settings. Verify them inside the guest."
                                                 : "First-boot setup needs an ISO writer. Install xorriso and refresh host capabilities."
                        color: LavenderPalette.textMuted
                    }
                    RUi.CheckBox {
                        id: initializeShares
                        Layout.fillWidth: true
                        visible: flow.linuxVm && flow.seedAvailable && (flow.requirement("files") || {}).value !== "none"
                        text: "Ask cloud-init to mount shared folders at first boot"
                        onVisibleChanged: if (!visible) checked = false
                    }
                    RUi.CheckBox {
                        id: installAgent
                        Layout.fillWidth: true
                        visible: flow.linuxVm && flow.seedAvailable
                        text: "Install and start the QEMU guest agent inside Linux. This lets the host manage the guest and may download packages."
                        onVisibleChanged: if (!visible) checked = false
                    }
                    // Hardware is never attached by default: each asked-for device is chosen from what this computer lists now.
                    Label { visible: flow.asksCamera; color: LavenderPalette.textPrimary; text: "Camera to share" }
                    ComboBox {
                        id: cameraChoice
                        objectName: "planCameraChoice"
                        visible: flow.asksCamera
                        Layout.fillWidth: true
                        model: ["Choose a camera"].concat(flow.cameraNodes)
                    }
                    // What choosing a camera for a virtual machine really hands over, said before Create, never after.
                    Label {
                        objectName: "cameraVmNote"
                        visible: flow.asksCamera && flow.isVm
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                        color: LavenderPalette.textPrimary
                        readonly property var route: cameraChoice.currentIndex > 0 ? flow.cameraRoute(cameraChoice.currentText) : ({})
                        text: "A virtual machine gets the camera as its whole USB device. This computer cannot use it while the VM runs."
                              + (route.usbNode ? " " + (route.product || route.videoNode) + " is USB device " + route.usbNode
                                                 + ((route.alsoCarries || []).length > 0 ? ", and the guest also gets what else it carries: " + route.alsoCarries.join("; ") + "." : ".") : "")
                              + (flow.cameraNodes.length === 0 ? " No USB camera is available to give to a virtual machine." : "")
                              + flow.unusableCameras.map(r => " " + r.reason).join("")
                    }
                    Label { visible: flow.asksUsb; color: LavenderPalette.textPrimary; text: "USB device to share" }
                    ComboBox {
                        id: usbChoice
                        objectName: "planUsbChoice"
                        visible: flow.asksUsb
                        Layout.fillWidth: true
                        model: ["Choose a USB device"].concat(flow.usbNodes)
                    }
                    Label {
                        objectName: "deviceChoiceNote"
                        visible: flow.asksCamera || flow.asksUsb
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                        color: LavenderPalette.textMuted
                        text: "The list is what this account can open right now. If a device is unplugged or renumbered before Create, creation is refused and you choose again."
                    }
                    // Whole home for a virtual machine: said plainly in the review, with what the guest still has to do.
                    Label {
                        objectName: "wholeHomeNote"
                        visible: flow.isVm && ((flow.requirement("files") || {}).value === "home" || (flow.requirement("files") || {}).value === "home-read")
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                        color: LavenderPalette.textPrimary
                        text: "Your whole home folder is shared with the virtual machine, "
                              + ((flow.requirement("files") || {}).value === "home-read" ? "to read only" : "to read and change")
                              + (initializeShares.checked ? ". Cloud-init will try to mount it at /mnt/host-home." : ". Mount it inside the guest. Windows needs the virtio-win virtiofs driver and WinFsp.")
                    }
                    Label {
                        visible: (flow.requirement("files") || {}).value === "chosen-read" || (flow.requirement("files") || {}).value === "chosen-write"
                        color: LavenderPalette.textPrimary
                        text: "Folders to share, one per line"
                    }
                    TextArea {
                        id: foldersArea
                        objectName: "planFolders"
                        visible: (flow.requirement("files") || {}).value === "chosen-read" || (flow.requirement("files") || {}).value === "chosen-write"
                        Layout.fillWidth: true
                        implicitHeight: 56
                    }


                    RowLayout {
                        visible: flow.direct && flow.plan.enforced && Object.values(flow.plan.enforced).some(v => v)
                        Layout.fillWidth: true
                        Label {
                            Layout.fillWidth: true
                            wrapMode: Text.WordWrap
                            color: LavenderPalette.textMuted
                            text: flow.plan.resources ? (flow.plan.enforced.cpu ? flow.plan.resources.cpu + " threads" : "") + (flow.plan.enforced.memory ? " · " + (flow.plan.resources.memoryMiB / 1024).toFixed(1) + " GiB RAM" : "") + (flow.plan.enforced.disk ? " · " + flow.plan.resources.diskGiB + " GiB disk" : "") : ""
                        }
                        Button {
                            objectName: "directResources"
                            text: flow.directDetails ? "Hide resources" : "Resources"
                            onClicked: flow.directDetails = !flow.directDetails
                        }
                    }
                    // Size: Light, Medium, Heavy in Simple; sliders with numbers in the other modes.
                    RowLayout {
                        visible: (flow.direct ? flow.directDetails : flow.simple) && !!flow.plan.presets && !!flow.plan.presets.light
                        Layout.fillWidth: true
                        Repeater {
                            model: Object.keys(flow.plan.presets || {})
                            Button {
                                required property var modelData
                                objectName: "preset_" + modelData
                                Layout.fillWidth: true
                                checkable: true
                                checked: (flow.preset.length === 0 ? "medium" : flow.preset) === modelData && !flow.sizes
                                readonly property var p: flow.plan.presets ? flow.plan.presets[modelData] : null
                                text: modelData.charAt(0).toUpperCase() + modelData.slice(1)
                                      + (p ? "\n" + p.cpu + " threads, " + (p.memoryMiB / 1024).toFixed(1) + " GiB" + (flow.plan.enforced && flow.plan.enforced.disk ? ", " + p.diskGiB + " GiB disk" : "") : "")
                                onClicked: { flow.sizes = null; flow.preset = modelData }
                            }
                        }
                    }
                    ColumnLayout {
                        objectName: "sizeSliders"
                        visible: (flow.direct ? flow.directDetails : !flow.simple) && flow.plan.provider.length > 0
                        Layout.fillWidth: true
                        RUi.CheckBox {
                            objectName: "linkSizes"
                            text: "Change all three together"
                            checked: flow.linked
                            onToggled: flow.linked = checked
                        }
                        Repeater {
                            model: [
                                { key: "cpu", limit: "cpu", title: "Processor threads", unit: "", max: 64, step: 1 },
                                { key: "memoryMiB", limit: "memory", title: "Memory", unit: "MiB", max: 262144, step: 256 },
                                { key: "diskGiB", limit: "disk", title: "Storage", unit: "GiB", max: 4096, step: 1 }
                            ]
                            RowLayout {
                                id: sizeRow
                                required property var modelData
                                Layout.fillWidth: true
                                readonly property bool enforced: !!flow.plan.enforced && flow.plan.enforced[modelData.limit] === true
                                readonly property int value: flow.currentSizes() ? flow.currentSizes()[modelData.key] : 0
                                readonly property int maxValue: Math.max(value, (flow.plan.presets && flow.plan.presets.heavy ? flow.plan.presets.heavy[modelData.key] * 2 : modelData.max))
                                Label { Layout.preferredWidth: 140; color: LavenderPalette.textPrimary; text: sizeRow.modelData.title }
                                Slider {
                                    objectName: "slider_" + sizeRow.modelData.key
                                    visible: sizeRow.enforced
                                    Layout.fillWidth: true
                                    from: sizeRow.modelData.step
                                    to: sizeRow.maxValue
                                    stepSize: sizeRow.modelData.step
                                    value: sizeRow.value
                                    onMoved: flow.setSize(sizeRow.modelData.key, Math.round(value / stepSize) * stepSize)
                                }
                                SpinBox {
                                    objectName: "spin_" + sizeRow.modelData.key
                                    visible: sizeRow.enforced
                                    editable: true
                                    from: sizeRow.modelData.step
                                    to: sizeRow.maxValue
                                    stepSize: sizeRow.modelData.step
                                    value: sizeRow.value
                                    onValueModified: flow.setSize(sizeRow.modelData.key, value)
                                }
                                Label {
                                    visible: sizeRow.enforced && sizeRow.modelData.unit.length > 0
                                    color: LavenderPalette.textMuted
                                    text: sizeRow.modelData.unit
                                }
                                Label {
                                    objectName: "notEnforced_" + sizeRow.modelData.key
                                    visible: !sizeRow.enforced
                                    Layout.fillWidth: true
                                    wrapMode: Text.WordWrap
                                    color: LavenderPalette.textMuted
                                    text: "Not enforced by " + flow.plan.providerName
                                }
                            }
                        }
                    }

                    Repeater {
                        model: flow.plan.warnings || []
                        Label {
                            required property var modelData
                            objectName: "planWarning"
                            Layout.fillWidth: true
                            wrapMode: Text.WordWrap
                            color: LavenderPalette.caution
                            text: modelData.text
                        }
                    }
                    Repeater {
                        model: flow.plan.errors || []
                        Label {
                            required property var modelData
                            objectName: "planError"
                            Layout.fillWidth: true
                            wrapMode: Text.WordWrap
                            color: LavenderPalette.danger
                            text: modelData.text
                        }
                    }
                    // A provider chosen by hand that cannot do what was answered (libvirt (system) and shared folders or sound, for
                    // one): the answers stay as they are, and a provider of the same kind that can do all of it is offered, if one is
                    // available here. Nothing is switched until it is picked.
                    Flow {
                        objectName: "providerAlternatives"
                        visible: !flow.direct && flow.plan.status === "invalid" && flow.chosenProvider.length > 0 && flow.alternativeProviders.length > 0
                        Layout.fillWidth: true
                        spacing: 4
                        Repeater {
                            model: flow.alternativeProviders
                            Button {
                                required property var modelData
                                objectName: "useProvider_" + modelData.id
                                text: "Use " + modelData.name + " instead"
                                onClicked: { flow.createError = ""; flow.chosenProvider = modelData.id }
                            }
                        }
                    }
                    Label {
                        objectName: "createError"
                        visible: flow.createError.length > 0
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                        color: LavenderPalette.danger
                        text: flow.createError
                    }

                }
            }
        }
        RowLayout {
                        objectName: "creationFooter"
                        visible: flow.reviewing && flow.plan.status !== "conflict"
                        Layout.fillWidth: true
                        Layout.margins: LavenderPalette.spacingLarge
                        Button {
                            objectName: "fullForm"
                            visible: !flow.direct && flow.advanced
                            text: "Every setting…"
                            onClicked: flow.fullFormRequested()
                        }
                        Item { Layout.fillWidth: true }
                        Button {
                            objectName: "planCreate"
                            text: "Create"
                            Layout.preferredWidth: flow.compact ? 120 : implicitWidth
                            highlighted: true
                            enabled: flow.plan.status === "ready" && hostStack.result.loaded && hostStack.result.blocking === 0
                                     && nameField.text.trim().length > 0 && flow.manager.connected && !flow.manager.creating
                                     && !flow.manager.nameTaken(nameField.text.trim()) && (flow.isVm || imageField.text.trim().length > 0)
                            onClicked: flow.create()
                        }
                    }
    }

    Component {
        id: singleChoice
        ItemDelegate {
            objectName: "choice_" + parent.choice.id
            width: parent ? parent.width : 0
            text: parent.choice.label
            Accessible.description: parent.choice.help || ""
            contentItem: Column {
                Label { text: parent.parent.text; color: LavenderPalette.textPrimary }
                Label {
                    visible: text.length > 0
                    width: scroller.availableWidth - 4 * LavenderPalette.spacingLarge
                    wrapMode: Text.WordWrap
                    color: LavenderPalette.textMuted
                    font.pixelSize: LavenderPalette.fontSizeSmall
                    text: parent.parent.parent.choice.help || ""
                }
            }
            onClicked: flow.setAnswer(parent.q.key, parent.choice.id)
        }
    }
    Component {
        id: multiChoice
        RUi.CheckBox {
            objectName: "choice_" + parent.choice.id
            text: parent.choice.label
            checked: flow.pendingDevices.indexOf(parent.choice.id) >= 0
            onToggled: {
                const next = flow.pendingDevices.filter(d => d !== parent.choice.id)
                if (checked) next.push(parent.choice.id)
                flow.pendingDevices = next
            }
        }
    }
}
