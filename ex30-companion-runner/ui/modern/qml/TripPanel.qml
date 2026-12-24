import QtQuick
import EX30 1.0

Item {
    id: panel
    objectName: "parkedTripPanel"
    width: 424
    height: childrenRect.height

    component Caption: Text {
        color: Theme.subtext
        font.family: Theme.displayFont
        font.pixelSize: 19
        font.weight: Font.Medium
        font.letterSpacing: 2
    }

    component TripRow: Item {
        id: row
        required property string label
        required property string value
        required property string unit
        width: panel.width
        height: 38

        Text {
            anchors.left: parent.left
            anchors.right: reading.left
            anchors.rightMargin: 18
            anchors.verticalCenter: parent.verticalCenter
            text: row.label
            color: Theme.subtext
            font.family: Theme.displayFont
            font.pixelSize: 23
            minimumPixelSize: 17
            fontSizeMode: Text.HorizontalFit
            elide: Text.ElideRight
        }
        Text {
            id: reading
            anchors.left: parent.horizontalCenter
            anchors.right: units.visible ? units.left : parent.right
            anchors.rightMargin: units.visible ? 5 : 0
            anchors.verticalCenter: parent.verticalCenter
            horizontalAlignment: Text.AlignRight
            text: row.value
            color: Theme.text
            font.family: Theme.displayFont
            font.pixelSize: 27
            font.features: ({ "tnum": 1 })
            minimumPixelSize: 18
            fontSizeMode: Text.HorizontalFit
            elide: Text.ElideRight
        }
        Text {
            id: units
            anchors.right: parent.right
            anchors.baseline: reading.baseline
            visible: row.value !== "—"
            text: row.unit
            color: Theme.subtext
            font.family: Theme.displayFont
            font.pixelSize: 20
        }
    }

    function decimal(v) { return v < 0 ? "—" : v.toFixed(1) }

    Caption {
        text: vehicle.consumptionFallback ? "SINCE LAST CHARGE · AAOS"
              : vehicle.consumptionPartial ? "SINCE BMS START"
              : vehicle.consumptionUsesBms ? "SINCE LAST CHARGE · BMS" : "SINCE LAST CHARGE"
    }
    Column {
        y: 34
        TripRow {
            label: "Distance"
            value: vehicle.tripKm < 0 ? "—" : vehicle.preciseDistance && vehicle.tripKm < 1000
                   ? vehicle.tripKm.toFixed(2) : Theme.fmtThousands(vehicle.tripKm)
            unit: "km"
        }
        TripRow { label: "Net energy"; value: panel.decimal(vehicle.tripKwhUsed); unit: "kWh" }
        TripRow { label: "Recovered"; value: panel.decimal(vehicle.tripRegenKwh); unit: "kWh" }
        TripRow {
            label: "Avg. consumption"
            value: panel.decimal(vehicle.tripEfficiency)
            unit: "kWh/100 km"
        }
    }

    Rectangle { y: 194; width: parent.width; height: 1; color: Theme.hairline }
    Caption { y: 205; text: "THIS SESSION" }
    Column {
        y: 239
        TripRow { height: 33; label: "Energy used"; value: panel.decimal(vehicle.consumedKwh); unit: "kWh" }
        TripRow { height: 33; label: "Recovered"; value: panel.decimal(vehicle.regenKwh); unit: "kWh" }
    }
}
