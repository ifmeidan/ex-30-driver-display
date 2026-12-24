import QtQuick
import EX30 1.0

Item {
    id: screen
    required property real clockBottom
    required property real footerTop
    property bool criticalHeat: false
    readonly property real gaugeOffset: 300
    readonly property bool parked: vehicle.gearAvailable && vehicle.gear === "P"

    SocCluster {
        x: Theme.sideInset
        y: 68
        visible: !screen.criticalHeat
    }

    PedalBar {
        anchors.horizontalCenter: parent.horizontalCenter
        anchors.horizontalCenterOffset: -screen.gaugeOffset
        y: 0
        visible: !screen.criticalHeat
        value: vehicle.brakePct
        fillColor: Theme.red
        label: "BRAKE"
    }

    BlinkerArrow {
        x: 682
        y: 78
        dir: -1
        active: vehicle.blinkerLeft
    }
    BlinkerArrow {
        x: 1182
        y: 78
        dir: 1
        active: vehicle.blinkerRight
    }

    // The critical warning occupies the center. Keep the original gear row
    // at its exact coordinates, while relocating the speed to the open left side.
    Item {
        anchors.horizontalCenter: parent.horizontalCenter
        y: screen.criticalHeat ? 390 : 0
        width: cluster.width
        height: screen.height - y
        clip: screen.criticalHeat
        SpeedCluster {
            id: cluster
            y: -parent.y
        }
    }

    PowerBar {
        anchors.horizontalCenter: parent.horizontalCenter
        anchors.horizontalCenterOffset: screen.gaugeOffset
        y: 0
        visible: !screen.criticalHeat
    }

    NavigationPanel {
        anchors.right: parent.right
        anchors.rightMargin: Theme.sideInset
        y: 77
        width: 445
        height: 286
        visible: !screen.criticalHeat && vehicle.gearAvailable
                 && (vehicle.gear === "D" || vehicle.gear === "R" || vehicle.gear === "N")
    }

    TripPanel {
        anchors.right: parent.right
        anchors.rightMargin: Theme.sideInset
        y: (screen.clockBottom + screen.footerTop - height) / 2
        visible: !screen.criticalHeat && screen.parked
    }

    Column {
        x: Theme.sideInset
        y: 110
        visible: screen.criticalHeat
        Text {
            text: vehicle.speedAvailable ? Math.round(vehicle.speed) : "–"
            color: vehicle.speedAvailable ? Theme.text : Theme.faint
            font.family: Theme.displayFont
            font.pixelSize: 156
            font.features: ({ "tnum": 1 })
        }
        Text {
            text: "km/h"
            color: Theme.subtext
            font.family: Theme.displayFont
            font.pixelSize: 29
        }
    }

    Column {
        x: 1495
        y: 120
        visible: screen.criticalHeat
        Text {
            text: vehicle.socUsesBms ? "BATTERY · BMS" : "BATTERY"
            color: Theme.subtext
            font.family: Theme.displayFont
            font.pixelSize: 19
            font.letterSpacing: 2
        }
        Row {
            spacing: 6
            Text {
                id: percent
                text: vehicle.socAvailable ? Math.round(vehicle.socPct) : "—"
                color: Theme.text
                font.family: Theme.displayFont
                font.pixelSize: 110
            }
            Text {
                visible: vehicle.socAvailable
                anchors.baseline: percent.baseline
                text: "%"
                color: Theme.subtext
                font.family: Theme.displayFont
                font.pixelSize: 39
            }
        }
    }
}
