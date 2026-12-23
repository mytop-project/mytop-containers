import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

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

    signal closed()
    /// Advanced: open the full container or VM form instead.
    signal fullFormRequested()
    signal settingsRequested()

    // What the person said so far. Everything else is worked out by the plan.
    property var answers: ({})
    property string chosenProvider: ""
    property string preset: ""
    /// Explicit sizes, or null for the preset.
    property var sizes: null
    property bool linked: true
    property string createError: ""
    /// The multi-answer question being filled in Simple, before Next.
    property var pendingDevices: []

    readonly property var questions: manager.planQuestions()
    readonly property var request: ({ answers: answers, provider: chosenProvider, preset: preset, resources: sizes, name: nameField.text })
    readonly property var plan: { manager.providers; manager.capabilities; return manager.plan(request) }
    readonly property var visible_: plan.visible ? plan.visible[uiMode] || [] : []
    readonly property bool simple: uiMode === "simple"
    readonly property bool advanced: uiMode === "advanced"
    /// Simple shows the first open question; the review comes once nothing is open.
    readonly property string currentQuestion: simple ? (visible_.length > 0 ? visible_[0] : "") : ""
    readonly property bool reviewing: plan.status === "ready" || plan.status === "invalid" || (!simple && plan.provider.length > 0)
    readonly property bool isVm: plan.family === "vm"

    color: LavenderPalette.surface
    objectName: "planCreatePage"

    Component.onCompleted: {
        manager.loadProviders()
        manager.loadCapabilities()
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
        createError = manager.createFromPlan(request, { name: nameField.text, image: imageField.text, installer: installerField.text, folders: folders })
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
                objectName: "planStartOver"
                visible: Object.keys(flow.answers).length > 0
                text: "Start over"
                flat: true
                onClicked: { flow.answers = ({}); flow.chosenProvider = ""; flow.sizes = null; flow.preset = "" }
            }
        }

        ScrollView {
            id: scroller
            Layout.fillWidth: true
            Layout.fillHeight: true
            contentWidth: availableWidth

            ColumnLayout {
                width: scroller.availableWidth
                spacing: LavenderPalette.spacing

                // Simple: what was answered, each one changeable.
                Flow {
                    Layout.fillWidth: true
                    Layout.leftMargin: LavenderPalette.spacingLarge
                    Layout.rightMargin: LavenderPalette.spacingLarge
                    visible: flow.simple && Object.keys(flow.answers).length > 0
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
                    visible: flow.simple && flow.currentQuestion.length > 0 && flow.currentQuestion !== "provider"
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
                        model: parent.q ? parent.q.choices : []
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
                    model: flow.simple ? [] : flow.visible_.filter(id => id !== "provider")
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
                        PlainComboBox {
                            objectName: "questionBox_" + (row.q ? row.q.key : "")
                            visible: !!row.q && !row.q.multi
                            Layout.fillWidth: true
                            model: row.q ? [row.req ? "" : "Choose…"].filter(s => s.length > 0).concat(row.q.choices.map(c => c.label)) : []
                            currentIndex: {
                                if (!row.q || !row.req) return 0
                                for (let i = 0; i < row.q.choices.length; ++i) if (row.q.choices[i].id === row.req.value) return i
                                return 0
                            }
                            onActivated: index => {
                                const offset = row.req ? 0 : 1
                                if (index - offset >= 0) flow.setAnswer(row.q.key, row.q.choices[index - offset].id)
                            }
                        }
                        Flow {
                            visible: !!row.q && row.q.multi
                            Layout.fillWidth: true
                            Repeater {
                                model: row.q && row.q.multi ? row.q.choices : []
                                LavenderCheckBox {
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
                    visible: flow.plan.status === "conflict"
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
                        Label {
                            Layout.fillWidth: true
                            wrapMode: Text.WordWrap
                            color: LavenderPalette.textMuted
                            font.pixelSize: LavenderPalette.fontSizeSmall
                            visible: !!flow.plan.conflict && flow.plan.conflict.resolutions.length > 0
                            text: "Any one of these would work:"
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

                // The review: what it will be, how big, its base and name, every warning. Create is the only button that makes anything.
                ColumnLayout {
                    objectName: "planReview"
                    visible: flow.reviewing && flow.plan.status !== "conflict"
                    Layout.fillWidth: true
                    Layout.margins: LavenderPalette.spacingLarge
                    spacing: LavenderPalette.spacing

                    Label {
                        objectName: "planSummary"
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                        font.bold: true
                        color: LavenderPalette.textPrimary
                        text: flow.plan.provider.length === 0 ? "" : (flow.simple
                              ? "A " + (flow.plan.isolation === "separate-computer" ? "separate computer" : flow.plan.isolation === "contained" ? "contained environment" : "integrated environment")
                                + (flow.isVm ? ": a virtual machine with its own system." : ": it runs on this computer's system, kept apart as its isolation says.")
                              : flow.plan.providerName + ", " + (flow.plan.isolation === "separate-computer" ? "Separate computer" : flow.plan.isolation === "contained" ? "Contained" : "Integrated"))
                    }
                    Label {
                        objectName: "planReason"
                        visible: !flow.simple
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                        color: LavenderPalette.textMuted
                        text: flow.plan.reason || ""
                    }

                    // Advanced: the provider by hand, each with whether it works and why not.
                    PlainComboBox {
                        id: providerBox
                        objectName: "providerBox"
                        visible: flow.advanced
                        Layout.fillWidth: true
                        readonly property var options: [{ id: "", text: "Pick for me" }].concat((flow.plan.candidates || []).map(c => {
                            const name = flow.manager.planProviders().filter(p => p.id === c.provider).map(p => p.name)[0] || c.provider
                            return { id: c.provider, text: name + (c.fits ? "" : " (" + (c.reasons.length > 0 ? c.reasons[0].text : "does not fit") + ")") }
                        }))
                        model: options.map(o => o.text)
                        currentIndex: Math.max(0, options.findIndex(o => o.id === flow.chosenProvider))
                        onActivated: index => flow.chosenProvider = options[index].id
                    }

                    // Size: Light, Medium, Heavy in Simple; sliders with numbers in the other modes.
                    RowLayout {
                        visible: flow.simple && !!flow.plan.presets && !!flow.plan.presets.light
                        Layout.fillWidth: true
                        Repeater {
                            model: ["light", "medium", "heavy"]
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
                        visible: !flow.simple && flow.plan.provider.length > 0
                        Layout.fillWidth: true
                        LavenderCheckBox {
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

                    // The base: an image for a container, an installer for a virtual machine.
                    Label { visible: !flow.isVm && flow.plan.create !== ""; color: LavenderPalette.textPrimary; text: "Start from" }
                    RowLayout {
                        visible: !flow.isVm && flow.plan.create !== ""
                        Layout.fillWidth: true
                        TextField {
                            id: imageField
                            objectName: "planImage"
                            Layout.fillWidth: true
                            // The image asked for (Templates and images), or the catalog's default; any image can be typed.
                            text: flow.initialImage.length > 0 ? flow.initialImage
                                  : (flow.manager.imageCatalog.filter(i => i.isDefault).map(i => i.ref)[0] || "")
                            placeholderText: "An image, such as registry.fedoraproject.org/fedora-toolbox:44"
                        }
                        Button {
                            id: suggestions
                            objectName: "planImageSuggestions"
                            text: "Suggested"
                            onClicked: suggestionMenu.open()
                            Menu {
                                id: suggestionMenu
                                y: suggestions.height
                                Repeater {
                                    model: flow.manager.imageCatalog
                                    MenuItem {
                                        required property var modelData
                                        text: modelData.name
                                        onTriggered: imageField.text = modelData.ref
                                    }
                                }
                            }
                        }
                    }
                    Label { visible: flow.isVm; color: LavenderPalette.textPrimary; text: "Installer image (optional)" }
                    TextField {
                        id: installerField
                        objectName: "planInstaller"
                        visible: flow.isVm
                        Layout.fillWidth: true
                        placeholderText: "Path to an installer, such as /home/you/Downloads/system.iso"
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
                    Label { color: LavenderPalette.textPrimary; text: "Name" }
                    TextField {
                        id: nameField
                        objectName: "planName"
                        Layout.fillWidth: true
                        placeholderText: "For example: tools"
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
                    Label {
                        objectName: "createError"
                        visible: flow.createError.length > 0
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                        color: LavenderPalette.danger
                        text: flow.createError
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        Button {
                            objectName: "fullForm"
                            visible: flow.advanced
                            text: "Every setting…"
                            onClicked: flow.fullFormRequested()
                        }
                        Item { Layout.fillWidth: true }
                        Button {
                            objectName: "planCreate"
                            text: "Create"
                            highlighted: true
                            enabled: flow.plan.status === "ready" && nameField.text.trim().length > 0 && flow.manager.connected && !flow.manager.creating
                                     && !flow.manager.nameTaken(nameField.text.trim())
                            onClicked: flow.create()
                        }
                    }
                }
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
        LavenderCheckBox {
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
