import QtQuick
import QtQuick.Controls

// A CheckBox whose label we draw ourselves. Some styles (Breeze through org.kde.desktop among them) build the label from their own
// theme colour and ignore the palette, which left dark text on our dark panels. Owning the contentItem makes the colour ours in every style.
CheckBox {
    id: control

    palette.windowText: LavenderPalette.textPrimary

    contentItem: Label {
        leftPadding: control.indicator && !control.mirrored ? control.indicator.width + control.spacing : 0
        rightPadding: control.indicator && control.mirrored ? control.indicator.width + control.spacing : 0
        text: control.text
        font: control.font
        color: LavenderPalette.textPrimary
        opacity: control.enabled ? 1 : 0.6
        wrapMode: Text.Wrap
        verticalAlignment: Text.AlignVCenter
    }
}
