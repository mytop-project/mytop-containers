pragma Singleton
import QtQuick
import com.oniimediaworks.rainbow.ui as RUi

// The only place these surfaces get their colors, spacing and type sizes. Colors follow the system color scheme
// (Breeze Light, Breeze Dark or whatever the person chose, accent included) and are read live, never cached, so the
// surfaces change when the theme does. Roles, not hex values: window and button for chrome, text roles for words, the
// highlight for the accent. Caution and danger are mytop-ui's notice colours (com.oniimediaworks.rainbow.ui, tracker #1034),
// derived from these same roles so they read at 4.5:1 on every surface here; spacing, radius and the shared measures come
// from mytop-ui's Tokens. ok has no shared tone yet and stays the Breeze text-safe green.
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
    // Inactive text: the window text moved toward the window, kept above 4.5:1 on Breeze Light and Dark.
    readonly property color textMuted: Qt.tint(system.windowText, Qt.rgba(system.window.r, system.window.g, system.window.b, dark ? 0.30 : 0.14))
    readonly property color textOnAccent: system.highlightedText
    readonly property color ok: dark ? "#4CD28A" : "#1B7A43"
    readonly property color caution: tones.cautionInk
    readonly property color danger: tones.dangerInk

    /// The notice colours (ink, plate and text of info, caution and danger) for these surfaces.
    readonly property RUi.NoticeColors tones: RUi.NoticeColors {
        ground: palette.surface
        overlaySurface: palette.surfaceRaised
        card: palette.system.base
        onSurface: palette.textPrimary
        onSurfaceMuted: palette.textMuted
        accent: palette.system.highlight
        danger: "#DA4453"
    }

    readonly property int spacing: RUi.Tokens.spaceSm
    readonly property int spacingLarge: RUi.Tokens.spaceLg
    readonly property int radius: RUi.Tokens.cornerCrisp
    readonly property int fontSize: 13
    readonly property int fontSizeSmall: 11
    readonly property int fontSizeTitle: 15
}
