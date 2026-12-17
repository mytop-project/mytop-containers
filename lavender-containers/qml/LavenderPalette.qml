pragma Singleton
import QtQuick

// The only place these surfaces get their colors, spacing and type sizes. Colors follow the system color scheme
// (Breeze Light, Breeze Dark or whatever the person chose, accent included) and are read live, never cached, so the
// surfaces change when the theme does. Roles, not hex values: window and button for chrome, text roles for words, the
// highlight for the accent. The tone colors (ok, caution, danger) are the Breeze text-safe variants for each theme.
QtObject {
    id: palette

    property SystemPalette system: SystemPalette { colorGroup: SystemPalette.Active }
    readonly property bool dark: system.window.hsvValue < 0.5

    readonly property color lavender: system.highlight
    readonly property color lavenderStrong: system.highlight
    readonly property color lavenderSoft: Qt.tint(system.window, Qt.rgba(system.highlight.r, system.highlight.g, system.highlight.b, 0.2))
    readonly property color surface: system.window
    readonly property color surfaceRaised: system.button
    readonly property color textPrimary: system.windowText
    // Inactive text: the window text moved toward the window, still above 4.5:1 on Breeze Light and Dark.
    readonly property color textMuted: Qt.tint(system.windowText, Qt.rgba(system.window.r, system.window.g, system.window.b, dark ? 0.32 : 0.28))
    readonly property color textOnAccent: system.highlightedText
    readonly property color ok: dark ? "#4CD28A" : "#1B7A43"
    readonly property color caution: dark ? "#F5A25A" : "#A84D00"
    readonly property color danger: dark ? "#FF8590" : "#B3202F"

    readonly property int spacing: 8
    readonly property int spacingLarge: 16
    readonly property int radius: 8
    readonly property int fontSize: 13
    readonly property int fontSizeSmall: 11
    readonly property int fontSizeTitle: 15
}
