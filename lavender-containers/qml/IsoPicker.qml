import QtQuick
import QtQuick.Dialogs

// Loaded only when the user presses Browse, so a system without the dialogs module still shows the form.
FileDialog {
    id: dialog

    signal chosen(string path)

    title: "Choose an image file"
    nameFilters: ["Disk images (*.iso *.img)", "All files (*)"]
    onAccepted: chosen(selectedFile.toString().replace(/^file:\/\//, ""))
    Component.onCompleted: open()
}
