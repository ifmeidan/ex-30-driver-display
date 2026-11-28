import QtQuick
import EX30 1.0

Row {
    id: corner
    property bool heatElevated: false
    property bool heatCritical: false
    property string now: Qt.formatTime(new Date(), "HH:mm")
    spacing: 26
    Timer {
        interval: 1000
        running: corner.visible
        repeat: true
        triggeredOnStart: true
        onTriggered: corner.now = Qt.formatTime(new Date(), "HH:mm")
    }
    component Reading: Text {
        font.family: Theme.displayFont
        font.pixelSize: 27
        font.features: ({ "tnum": 1 })
        color: Theme.text
        verticalAlignment: Text.AlignVCenter
        height: 42
    }
    Row {
        visible: corner.heatElevated
        spacing: 6
        readonly property color severity: corner.heatCritical ? Theme.red : Theme.amber
        DisplayIcon {
            id: heat
            kind: "batteryHeat"
            width: 39; height: 39
            anchors.verticalCenter: parent.verticalCenter
            ink: parent.severity
            SequentialAnimation on opacity {
                running: corner.visible && corner.heatElevated && !corner.heatCritical
                loops: Animation.Infinite
                onRunningChanged: if (!running) heat.opacity = 1
                NumberAnimation { from: 1; to: 0.22; duration: 800; easing.type: Easing.InOutSine }
                NumberAnimation { from: 0.22; to: 1; duration: 800; easing.type: Easing.InOutSine }
            }
        }
        Reading { text: Math.round(vehicle.batteryTemp) + " °C"; color: parent.severity }
    }
    Row {
        spacing: 6
        DisplayIcon { kind: "outside"; width: 29; height: 29; anchors.verticalCenter: parent.verticalCenter }
        Reading { text: vehicle.ambientTempAvailable ? Math.round(vehicle.ambientTemp) + " °C" : "—" }
    }
    Reading { text: corner.now }
}
