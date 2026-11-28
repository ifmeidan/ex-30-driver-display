import QtQuick
import EX30 1.0

// The dashboard shows a badge only for a link that needs attention.
Row {
    id: badge
    property string label: ""

    spacing: 8

    Rectangle {
        id: dot
        width: 8
        height: 8
        radius: 4
        anchors.verticalCenter: parent.verticalCenter
        color: Theme.amber

        SequentialAnimation on opacity {
            running: badge.visible
            loops: Animation.Infinite
            onRunningChanged: if (!running) dot.opacity = 1
            NumberAnimation { from: 1; to: 0.25; duration: 750; easing.type: Easing.InOutSine }
            NumberAnimation { from: 0.25; to: 1; duration: 750; easing.type: Easing.InOutSine }
        }
    }
    Text {
        anchors.verticalCenter: parent.verticalCenter
        text: badge.label
        color: Theme.subtext
        font.family: Theme.displayFont
        font.pixelSize: 14
        font.weight: Font.DemiBold
        font.letterSpacing: 2
    }
}
