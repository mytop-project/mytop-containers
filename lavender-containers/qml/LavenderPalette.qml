pragma Singleton
import QtQuick

// The only place these surfaces get their colors, spacing and type sizes. When the shared token package exists,
// replace this file (or make it read from the package); nothing else changes.
// Onii Lavender is #AAA4E6. Lilac, the mobile variant, would swap `lavender` and its family.
QtObject {
    readonly property color lavender: "#AAA4E6"
    readonly property color lavenderStrong: "#7F77D6"
    readonly property color lavenderSoft: "#E4E2F8"
    readonly property color surface: "#1F1C36"
    readonly property color surfaceRaised: "#2B2748"
    readonly property color onSurface: "#F2F1FB"
    readonly property color onSurfaceMuted: "#BDB9DE"
    readonly property color onLavender: "#1F1C36"
    readonly property color ok: "#8FD6A8"
    readonly property color caution: "#F0C98A"
    readonly property color danger: "#F2A0A8"

    readonly property int spacing: 8
    readonly property int spacingLarge: 16
    readonly property int radius: 8
    readonly property int fontSize: 13
    readonly property int fontSizeSmall: 11
    readonly property int fontSizeTitle: 15
}
