import QtQuick
import EX30 1.0

Item {
    id: soc
    width: 340
    height: 285
    property real shownSoc: vehicle.socPct
    Behavior on shownSoc { NumberAnimation { duration: 400 } }

    Text {
        text: vehicle.socUsesBms ? "BATTERY · BMS"
              : vehicle.socFallback ? "BATTERY · AAOS" : "BATTERY"
        color: Theme.subtext
        font.family: Theme.displayFont
        font.pixelSize: 19
        font.letterSpacing: 2.2
    }
    Row {
        y: 25
        spacing: 5
        Text {
            id: value
            text: vehicle.socAvailable ? soc.shownSoc.toFixed(vehicle.socUsesBms ? 1 : 0) : "—"
            color: Theme.text
            font.family: Theme.displayFont
            font.pixelSize: vehicle.socUsesBms ? (soc.shownSoc >= 99.95 ? 93 : 112) : 122
            font.features: ({ "tnum": 1 })
        }
        Text {
            visible: vehicle.socAvailable
            anchors.baseline: value.baseline
            text: "%"
            color: Theme.subtext
            font.family: Theme.displayFont
            font.pixelSize: 50
        }
    }
    Rectangle {
        y: 180
        width: parent.width
        height: 8
        radius: 4
        color: Theme.faint
        Rectangle {
            visible: vehicle.socAvailable
            width: parent.width * Math.max(0, Math.min(1, soc.shownSoc / 100))
            height: parent.height
            radius: parent.radius
            color: soc.shownSoc <= 10 ? Theme.red : soc.shownSoc <= 20 ? Theme.amber : Theme.green
        }
    }
    Row {
        y: 222
        spacing: 12
        DisplayIcon {
            kind: "batteryHeat"
            ink: Theme.subtext
            width: 34
            height: 34
        }
        Text {
            anchors.verticalCenter: parent.verticalCenter
            text: vehicle.batteryTempAvailable ? Math.round(vehicle.batteryTemp) + " °C" : "—"
            color: Theme.subtext
            font.family: Theme.displayFont
            font.pixelSize: 28
        }
    }
}
