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

    // Use the existing summary area so session totals and the footer stay put.
    component Cell: Text {
        color: parent.heading ? Theme.subtext : Theme.text
        font.family: Theme.displayFont
        font.pixelSize: parent.heading ? 19 : 25
        font.features: ({ "tnum": 1 })
        fontSizeMode: Text.HorizontalFit
        minimumPixelSize: 16
        horizontalAlignment: Text.AlignRight
    }

    component CapacityRow: Row {
        required property string capacity
        required property string energy
        required property string average
        property bool heading: false
        height: heading ? 25 : 32

        Cell { width: 120; text: parent.capacity; horizontalAlignment: Text.AlignLeft }
        Cell { width: 132; text: parent.energy }
        Cell { width: 172; text: parent.average }
    }

    Caption {
        text: vehicle.consumptionFallback ? "SINCE LAST CHARGE · AAOS"
              : vehicle.consumptionUsesBms ? "SINCE LAST CHARGE · BMS" : "SINCE LAST CHARGE"
    }
    Column {
        y: 34
        TripRow {
            height: vehicle.bmsComparison ? 33 : 38
            label: "Distance"
            value: vehicle.tripKm < 0 ? "—" : vehicle.preciseDistance && vehicle.tripKm < 1000
                   ? vehicle.tripKm.toFixed(2) : Theme.fmtThousands(vehicle.tripKm)
            unit: "km"
        }
        TripRow {
            visible: !vehicle.bmsComparison
            label: "Net energy"; value: panel.decimal(vehicle.tripKwhUsed); unit: "kWh"
        }
        TripRow {
            height: vehicle.bmsComparison ? 33 : 38
            label: "Recovered"; value: panel.decimal(vehicle.tripRegenKwh); unit: "kWh"
        }
        TripRow {
            visible: !vehicle.bmsComparison
            label: "Avg. consumption"
            value: panel.decimal(vehicle.tripEfficiency)
            unit: "kWh/100 km"
        }
        Column {
            visible: vehicle.bmsComparison
            objectName: "parkedCapacityComparison"
            CapacityRow { heading: true; capacity: "Capacity"; energy: "Net kWh"; average: "kWh/100 km" }
            CapacityRow {
                capacity: "66 kWh"
                energy: vehicle.bmsKwh66 < 0 ? "—" : vehicle.bmsKwh66.toFixed(2)
                average: panel.decimal(vehicle.bmsAvg66)
            }
            CapacityRow {
                capacity: "69 kWh"
                energy: vehicle.bmsKwh69 < 0 ? "—" : vehicle.bmsKwh69.toFixed(2)
                average: panel.decimal(vehicle.bmsAvg69)
            }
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
