import QtQuick
import EX30 1.0

Rectangle {
    id: alert
    x: 507; y: 100
    width: 906; height: 269
    radius: 20
    color: Theme.day ? "#f8e9e3" : "#332323"
    border.width: 2
    border.color: Theme.day ? "#d8b9af" : "#52413e"
    readonly property color warningInk: Theme.day ? "#a43e28" : "#ff9b83"

    Rectangle {
        x: 0; y: 28
        width: 5; height: 213
        color: alert.warningInk
    }
    DisplayIcon {
        kind: "batteryHeat"
        ink: alert.warningInk
        anchors.horizontalCenter: parent.horizontalCenter
        y: 19
        width: 70; height: 70
    }
    Text {
        anchors.horizontalCenter: parent.horizontalCenter
        y: 151 - baselineOffset
        text: "Critical battery temperature"
        font.family: Theme.displayFont
        font.pixelSize: 64
        color: Theme.text
    }
    Text {
        anchors.horizontalCenter: parent.horizontalCenter
        y: 218 - baselineOffset
        text: Math.round(vehicle.batteryTemp) + " °C"
        font.family: Theme.displayFont
        font.pixelSize: 52
        font.features: ({ "tnum": 1 })
        color: alert.warningInk
    }
}
