import QtQuick
import EX30 1.0

Item {
    id: footer
    height: 72
    // Measured from the top of this strip: 408 + 36 = 444 on the design canvas.
    readonly property int readingBaseline: 36
    readonly property bool compareBms: vehicle.bmsComparison
                                       && vehicle.bmsAvg66 >= 0 && vehicle.bmsAvg69 >= 0

    component ComparisonColumn: Item {
        id: column
        required property string caption
        required property string reading
        property bool units: false
        width: units ? 112 : 78
        height: 48
        Text {
            width: parent.width
            y: -16
            horizontalAlignment: Text.AlignHCenter
            text: column.caption
            font.family: Theme.displayFont
            font.pixelSize: 18
            color: Theme.subtext
        }
        Text {
            width: parent.width
            y: footer.readingBaseline - baselineOffset
            horizontalAlignment: Text.AlignHCenter
            text: column.reading
            font.family: Theme.displayFont
            font.pixelSize: column.units ? 19 : 30
            font.features: ({ "tnum": 1 })
            minimumPixelSize: 15
            fontSizeMode: Text.HorizontalFit
            color: column.units ? Theme.subtext : Theme.text
        }
    }

    component Metric: Item {
        id: metric
        property string iconKind: ""
        property string endpoint: ""
        required property string reading
        property string unit: ""
        readonly property real markWidth: endpoint ? 68 : iconKind ? 35 : 0
        implicitWidth: markWidth + (markWidth ? 10 : 0) + number.implicitWidth
                       + (units.visible ? 5 + units.implicitWidth : 0)
        height: 48

        Item {
            visible: metric.endpoint.length > 0
            width: 68; height: 32; y: 9
            Rectangle {
                width: 61; height: parent.height; radius: 5
                color: "transparent"; border.width: 2.5; border.color: Theme.subtext
                Text {
                    anchors.centerIn: parent
                    text: metric.endpoint
                    color: Theme.subtext; font.family: Theme.displayFont; font.pixelSize: 22
                }
            }
            Rectangle { x: 65; y: 9; width: 3; height: 14; radius: 1.5; color: Theme.subtext }
        }
        DisplayIcon {
            kind: metric.iconKind
            visible: kind.length > 0
            width: 35; height: 35; y: 7
        }
        Text {
            id: number
            x: metric.markWidth ? metric.markWidth + 10 : 0
            y: footer.readingBaseline - baselineOffset
            text: metric.reading
            font.family: Theme.displayFont; font.pixelSize: 32
            font.features: ({ "tnum": 1 })
            color: Theme.text
        }
        Text {
            id: units
            anchors.left: number.right
            anchors.leftMargin: 5
            anchors.baseline: number.baseline
            visible: metric.unit.length > 0 && metric.reading !== "—"
            text: metric.unit
            font.family: Theme.displayFont; font.pixelSize: 20
            color: Theme.subtext
        }
    }

    Metric {
        objectName: "rangeEmpty"
        x: Theme.sideInset
        endpoint: "0%"; unit: "km"
        reading: vehicle.rangeKm >= 0 ? Theme.fmtThousands(vehicle.rangeKm) : "—"
    }
    Metric {
        objectName: "rangeReserve"
        x: Theme.sideInset + 216
        endpoint: "10%"; unit: "km"
        reading: vehicle.rangeTo10Km >= 0 ? Theme.fmtThousands(vehicle.rangeTo10Km) : "—"
    }
    // In Drive, the gear row owns the center. During charging the pack
    // temperature takes this position under the charge curve.
    Metric {
        objectName: "chargeTemperature"
        visible: vehicle.isCharging
        anchors.horizontalCenter: parent.horizontalCenter
        iconKind: "batteryHeat"; unit: "°C"
        reading: vehicle.batteryTempAvailable ? Math.round(vehicle.batteryTemp).toString() : "—"
    }
    Row {
        id: trip
        objectName: "tripReadings"
        visible: !vehicle.isCharging
        anchors.right: divider.left
        anchors.rightMargin: 38
        spacing: footer.compareBms ? 20 : 42
        Row {
            objectName: "bmsComparisonReadings"
            visible: footer.compareBms
            spacing: 10
            ComparisonColumn { caption: "66 kWh"; reading: vehicle.bmsAvg66.toFixed(1) }
            ComparisonColumn { caption: "69 kWh"; reading: vehicle.bmsAvg69.toFixed(1) }
            ComparisonColumn { caption: "BMS"; reading: "kWh/100 km"; units: true }
        }
        Metric {
            objectName: "averageConsumption"
            visible: !footer.compareBms
            // The BMS label occupies the icon's width at long trip distances.
            iconKind: (vehicle.consumptionUsesBms || vehicle.consumptionFallback) && vehicle.tripEfficiency >= 0 ? "" : "efficiency"
            unit: vehicle.consumptionUsesBms ? "kWh/100 km · BMS"
                  : vehicle.consumptionFallback ? "kWh/100 km · AAOS" : "kWh/100 km"
            reading: vehicle.tripEfficiency >= 0 ? vehicle.tripEfficiency.toFixed(1) : "—"
        }
        Metric {
            objectName: "distanceSinceCharge"
            iconKind: "plug"; unit: "km"
            reading: vehicle.tripKm < 0 ? "—" : vehicle.preciseDistance && vehicle.tripKm < 1000
                   ? vehicle.tripKm.toFixed(2) : Theme.fmtThousands(vehicle.tripKm)
        }
    }
    Rectangle {
        id: divider
        anchors.right: odometer.left
        anchors.rightMargin: 20
        visible: trip.visible
        y: 8; width: 1.5; height: 35
        color: Theme.hairline
    }
    Metric {
        id: odometer
        objectName: "odometerReading"
        anchors.right: parent.right
        anchors.rightMargin: Theme.sideInset
        unit: "km"
        reading: vehicle.odometerAvailable ? Theme.fmtThousands(vehicle.odometer) : "—"
    }
}
