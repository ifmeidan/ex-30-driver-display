import QtQuick
import EX30 1.0

Item {
    id: row
    required property string title
    required property string status
    required property bool connected
    readonly property color statusColor: connected ? "#9ac6ac" : "#e9b976"

    width: 712
    height: 40
    Rectangle {
        width: 14; height: 14; radius: 7
        anchors.verticalCenter: parent.verticalCenter
        color: row.statusColor
    }
    Text {
        x: 36
        anchors.verticalCenter: parent.verticalCenter
        font.family: Theme.displayFont
        font.pixelSize: 36
        color: "#e5ebe8"
        text: row.title
    }
    Text {
        anchors.right: parent.right
        anchors.verticalCenter: parent.verticalCenter
        font.family: Theme.displayFont
        font.pixelSize: 28
        color: row.statusColor
        text: row.status
    }
}
