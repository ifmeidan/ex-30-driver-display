import QtQuick
import EX30 1.0

Item {
    id: panel
    objectName: "parkedTripPanel"
    width: 424
    height: 304

    component Caption: Text {
        color: Theme.subtext
        font.family: Theme.displayFont
        font.pixelSize: 19
        font.weight: Font.Medium
        font.letterSpacing: 2
    }

    component TripRow: Item {
        required property string label
        required property string value
        width: panel.width
        height: 38
        Text {
            anchors.left: parent.left
            anchors.verticalCenter: parent.verticalCenter
            text: parent.label
            color: Theme.subtext
            font.family: Theme.displayFont
            font.pixelSize: 23
        }
        Text {
            anchors.right: parent.right
            anchors.verticalCenter: parent.verticalCenter
            text: parent.value
            color: Theme.text
            font.family: Theme.displayFont
            font.pixelSize: 27
            font.features: ({ "tnum": 1 })
        }
    }

    function energy(kwh) { return kwh < 0 ? "—" : kwh.toFixed(1) + " kWh" }

    Caption { text: "SINCE LAST CHARGE" }
    Column {
        y: 34
        TripRow {
            label: "Distance"
            value: vehicle.tripKm < 0 ? "—" : Theme.fmtThousands(vehicle.tripKm) + " km"
        }
        TripRow { label: "Net energy"; value: panel.energy(vehicle.tripKwhUsed) }
        TripRow { label: "Recovered"; value: panel.energy(vehicle.tripRegenKwh) }
        TripRow {
            label: "Avg. consumption"
            value: vehicle.tripEfficiency < 0 ? "—" : vehicle.tripEfficiency.toFixed(1) + " kWh/100 km"
        }
    }

    Rectangle { y: 194; width: parent.width; height: 1; color: Theme.hairline }
    Caption { y: 205; text: "THIS SESSION" }
    Column {
        y: 239
        TripRow { height: 33; label: "Energy used"; value: panel.energy(vehicle.consumedKwh) }
        TripRow { height: 33; label: "Recovered"; value: panel.energy(vehicle.regenKwh) }
    }
}
