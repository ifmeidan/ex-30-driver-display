import QtQuick

Rectangle {
    id: splash
    property bool active: false
    signal finished()

    visible: active
    color: "black"

    Rectangle {
        id: litFrame
        anchors.fill: parent
        color: "#030607"
        opacity: 0

        Image {
            anchors.centerIn: parent
            anchors.verticalCenterOffset: 5
            width: 1204
            height: 308
            source: "volvo-wordmark.svg"
        }
    }

    SequentialAnimation {
        running: splash.active
        PropertyAction { target: litFrame; property: "opacity"; value: 0 }
        PauseAnimation { duration: 190 }
        NumberAnimation {
            target: litFrame; property: "opacity"
            from: 0; to: 1; duration: 1260
            easing.type: Easing.InOutQuad
        }
        ScriptAction { script: splash.finished() }
    }
}
