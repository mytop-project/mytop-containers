import QtQuick
import QtQuick.Controls

// A CheckBox whose label is drawn in the palette's text colour. The style's own label colour is dark and vanishes on our dark panels.
CheckBox {
    palette.windowText: LavenderPalette.textPrimary
}
