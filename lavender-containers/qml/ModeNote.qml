import QtQuick
import QtQuick.Controls

// The discoverable pointer to the UI mode (tracker #1016 section 2), at the foot of Create and of an environment's page.
Label {
    id: note
    signal settingsRequested()
    objectName: "modeNote"
    color: LavenderPalette.textMuted
    font.pixelSize: LavenderPalette.fontSizeSmall
    wrapMode: Text.WordWrap
    text: "Too much information? Want more control? <a href=\"settings\">Change UI mode in Settings.</a>"
    textFormat: Text.StyledText
    linkColor: LavenderPalette.lavender
    onLinkActivated: note.settingsRequested()
    Accessible.role: Accessible.Link
    Accessible.name: "Change UI mode in Settings"
    Accessible.onPressAction: note.settingsRequested()
    HoverHandler { cursorShape: note.hoveredLink.length > 0 ? Qt.PointingHandCursor : Qt.ArrowCursor }
}
