import QtQuick
import EX30 1.0

Item {
    id: screen
    property bool awake: false
    property bool criticalHeat: false

    property real shownSoc: vehicle.socPct
    property real shownKw: vehicle.chargePowerKw
    Behavior on shownSoc { NumberAnimation { duration: 400 } }
    Behavior on shownKw { NumberAnimation { duration: 300 } }

    Row {
        x: 72; y: 20
        spacing: 10
        DisplayIcon {
            kind: "plug"; ink: Theme.subtext
            width: 29; height: 29
            anchors.verticalCenter: parent.verticalCenter
        }
        Text {
            text: "Charging"
            font.family: Theme.displayFont
            font.pixelSize: 27
            color: Theme.text
        }
    }

    Text {
        x: 72; y: 128 - baselineOffset
        text: vehicle.socUsesBms ? "BATTERY · BMS"
              : vehicle.socFallback ? "BATTERY · AAOS" : "BATTERY"
        font.family: Theme.displayFont
        font.pixelSize: 20
        font.letterSpacing: 2.1
        color: Theme.subtext
    }
    Text {
        id: percent
        x: 72; y: (screen.criticalHeat ? 264 : 282) - baselineOffset
        text: vehicle.socAvailable ? screen.shownSoc.toFixed(1) : "—"
        font.family: Theme.displayFont
        font.pixelSize: screen.criticalHeat ? 112 : 125
        font.letterSpacing: -4
        font.features: ({ "tnum": 1 })
        color: Theme.text
    }
    Text {
        anchors.left: percent.right
        anchors.leftMargin: 6
        anchors.baseline: percent.baseline
        text: "%"
        visible: vehicle.socAvailable
        font.family: Theme.displayFont
        font.pixelSize: 49
        color: Theme.subtext
    }
    Rectangle {
        x: 72; y: screen.criticalHeat ? 311 : 322
        width: screen.criticalHeat ? 283 : 408
        height: 9; radius: 5
        color: Theme.faint
        Rectangle {
            width: vehicle.socAvailable ? parent.width * Math.max(0, Math.min(1, screen.shownSoc / 100)) : 0
            height: parent.height
            radius: parent.radius
            color: Theme.green
        }
    }

    Text {
        objectName: "chargeTarget"
        x: 72; y: 378 - baselineOffset
        visible: vehicle.chargeTargetPct >= 0
        text: vehicle.chargeTargetPct >= 0 ? "Target " + Number(vehicle.chargeTargetPct.toFixed(2)) + "%" : ""
        font.family: Theme.displayFont
        font.pixelSize: 27
        color: Theme.subtext
    }

    ChargeCurve {
        x: 632; y: 151
        width: 702; height: 162
        visible: screen.awake && !screen.criticalHeat
    }

    Text {
        x: 1510; y: 160 - baselineOffset
        text: "CHARGING POWER"
        font.family: Theme.displayFont
        font.pixelSize: 20
        font.letterSpacing: 2.1
        color: Theme.subtext
    }
    Text {
        id: power
        x: 1510; y: 258 - baselineOffset
        text: vehicle.chargePowerAvailable ? Number(screen.shownKw.toFixed(1)).toString() : "—"
        font.family: Theme.displayFont
        font.pixelSize: 93
        font.letterSpacing: -3
        font.features: ({ "tnum": 1 })
        color: Theme.text
    }
    Text {
        anchors.left: power.right
        anchors.leftMargin: 7
        anchors.baseline: power.baseline
        text: "kW"
        visible: vehicle.chargePowerAvailable
        font.family: Theme.displayFont
        font.pixelSize: 39
        color: Theme.subtext
    }
    Text {
        objectName: "chargeRemaining"
        x: 1510; y: 322 - baselineOffset
        visible: vehicle.chargeTimeRemainingS > 0
        text: {
            if (vehicle.chargeTimeRemainingS <= 0) return ""
            const minutes = Math.ceil(vehicle.chargeTimeRemainingS / 60)
            const hours = Math.floor(minutes / 60)
            const remainder = minutes % 60
            if (hours === 0) return minutes + " min remaining"
            return hours + " h" + (remainder ? " " + remainder + " min" : "") + " remaining"
        }
        font.family: Theme.displayFont
        font.pixelSize: 27
        color: Theme.subtext
    }
}
