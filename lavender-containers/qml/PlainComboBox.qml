import QtQuick
import QtQuick.Controls

// A ComboBox that the mouse wheel never changes. Scrolling a long form with the pointer over a combo must scroll the
// form, not change a setting nobody meant to touch. The wheel is handed to `scroller` (a Flickable) when there is one.
ComboBox {
    id: combo

    property Flickable scroller

    WheelHandler {
        acceptedDevices: PointerDevice.Mouse | PointerDevice.TouchPad
        onWheel: event => {
            const flick = combo.scroller
            if (flick) {
                const limit = Math.max(0, flick.contentHeight - flick.height)
                flick.contentY = Math.max(0, Math.min(limit, flick.contentY - event.angleDelta.y))
            }
        }
    }
}
