import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// Settings (tracker #1016 section 1): the UI mode and what the size presets keep back, then on their own tab the providers
// this computer has. Two tabs keep both whole on a small screen.
Rectangle {
    id: page
    required property var manager
    /// 0: UI mode, 1: Providers.
    property int currentTab: 0
    signal tabChosen(int index)

    color: LavenderPalette.surface

    readonly property var modes: [
        { id: "simple", title: "Simple", note: "Asks only what it cannot work out, explains outcomes and keeps technical words out of the way." },
        { id: "intermediate", title: "Intermediate", note: "Also shows what was worked out and why, and lets you change each assumption." },
        { id: "advanced", title: "Advanced", note: "Also lets you choose the provider and every setting by hand, still checked before anything is made." }
    ]

    ColumnLayout {
        anchors.fill: parent
        spacing: 0

        TabBar {
            id: tabs
            objectName: "settingsTabs"
            Layout.fillWidth: true
            currentIndex: page.currentTab
            onCurrentIndexChanged: if (currentIndex !== page.currentTab) page.tabChosen(currentIndex)
            TabButton { objectName: "settingsTab_mode"; text: "UI mode" }
            TabButton { objectName: "settingsTab_providers"; text: "Providers" }
        }

        StackLayout {
            Layout.fillWidth: true
            Layout.fillHeight: true
            currentIndex: tabs.currentIndex

            ScrollView {
                id: scroller
                contentWidth: availableWidth
                ColumnLayout {
                    width: scroller.availableWidth
                    spacing: LavenderPalette.spacing

                    Label {
                        objectName: "uiModeHeading"
                        Layout.fillWidth: true
                        Layout.margins: LavenderPalette.spacingLarge
                        Layout.bottomMargin: 0
                        wrapMode: Text.WordWrap
                        color: LavenderPalette.textMuted
                        text: "Changes how much this window shows and asks. It never changes an environment or what it can reach."
                    }
                    ButtonGroup { id: modeGroup }
                    Repeater {
                        model: page.modes
                        RadioButton {
                            id: modeButton
                            required property var modelData
                            objectName: "uiMode_" + modelData.id
                            Layout.fillWidth: true
                            Layout.leftMargin: LavenderPalette.spacing
                            ButtonGroup.group: modeGroup
                            checked: page.manager.uiMode === modelData.id
                            text: modelData.title
                            Accessible.description: modelData.note
                            onToggled: if (checked) page.manager.uiMode = modelData.id
                            contentItem: Column {
                                leftPadding: modeButton.indicator.width + modeButton.spacing
                                Label { text: modeButton.text; color: LavenderPalette.textPrimary }
                                Label {
                                    width: scroller.availableWidth - 4 * LavenderPalette.spacingLarge
                                    wrapMode: Text.WordWrap
                                    color: LavenderPalette.textMuted
                                    font.pixelSize: LavenderPalette.fontSizeSmall
                                    text: modeButton.modelData.note
                                }
                            }
                        }
                    }
                    Label {
                        objectName: "hostReserve"
                        Layout.fillWidth: true
                        Layout.margins: LavenderPalette.spacingLarge
                        wrapMode: Text.WordWrap
                        color: LavenderPalette.textMuted
                        font.pixelSize: LavenderPalette.fontSizeSmall
                        readonly property var r: page.manager.hostReserve
                        text: "Suggested sizes keep " + r.threads + " processor threads, " + r.memoryPercent + "% of memory (at least "
                              + Math.round(r.memoryMinMiB / 1024) + " GiB) and " + r.diskGiB + " GiB of storage for this computer."
                    }
                }
            }

            ProvidersPage { manager: page.manager }
        }
    }
}
