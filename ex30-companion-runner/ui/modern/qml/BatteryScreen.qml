import QtQuick
import EX30 1.0

// The loader in Main is enabled only for the parked, opt-in battery display.
Rectangle {
    id: screen
    objectName: "parkedBatteryScreen"
    color: Theme.bg
    readonly property bool test: vehicle.batteryMode === "test"
    readonly property var dataPoints: vehicle.batteryReadings
    readonly property color accent: test ? Theme.amber : Theme.green

    function number(key, decimals) {
        const value = dataPoints[key]
        return typeof value === "number" && isFinite(value) ? value.toFixed(decimals) : "—"
    }

    component Label: Text {
        color: Theme.subtext
        font.family: Theme.displayFont
        font.pixelSize: 25
    }

    component Reading: Item {
        id: metric
        required property string name
        required property string field
        required property string unit
        property int decimals: 1
        width: 397
        height: 137
        Label { text: metric.name }
        Label {
            id: value
            objectName: "battery_" + metric.field
            y: 104 - baselineOffset
            text: screen.number(metric.field, metric.decimals)
            color: Theme.text
            font.pixelSize: 66
            font.features: ({ "tnum": 1 })
        }
        Label {
            anchors.left: value.right
            anchors.leftMargin: 8
            anchors.baseline: value.baseline
            visible: value.text !== "—"
            text: metric.unit
            font.pixelSize: 32
        }
    }

    Row {
        x: 72; y: 27
        spacing: 20
        Label {
            text: "Battery"
            color: Theme.text
            font.pixelSize: 35
            font.weight: Font.Medium
        }
        Rectangle {
            width: 10; height: 10; radius: 5
            anchors.verticalCenter: parent.verticalCenter
            color: screen.accent
        }
        Label {
            anchors.verticalCenter: parent.verticalCenter
            text: screen.test ? "Test readings · Unverified OBD values" : "Live readings"
            color: screen.test ? Theme.amber : Theme.subtext
        }
    }
    Label {
        anchors.right: parent.right
        anchors.rightMargin: 348
        y: 37
        text: "− Charging     + Discharging"
        font.pixelSize: 23
    }
    Label {
        anchors.right: parent.right
        anchors.rightMargin: 72
        y: 37
        text: "Tap for dashboard"
        font.pixelSize: 23
    }
    Rectangle { x: 72; y: 92; width: 1776; height: 2; color: Theme.faint }

    Label {
        x: 72; y: 135
        text: screen.test ? "Cell voltage spread" : "State of charge"
        font.pixelSize: 28
    }
    Label {
        id: mainValue
        objectName: "batteryHighlight"
        x: 65; y: 283 - baselineOffset
        text: screen.test ? screen.number("delta_mv", 0) : screen.number("charge", 1)
        color: Theme.text
        font.pixelSize: 126
        font.letterSpacing: -4
        font.features: ({ "tnum": 1 })
    }
    Label {
        anchors.left: mainValue.right
        anchors.leftMargin: 12
        anchors.baseline: mainValue.baseline
        visible: mainValue.text !== "—"
        text: screen.test ? "mV" : "%"
        font.pixelSize: 48
    }

    Rectangle {
        visible: !screen.test
        x: 72; y: 329
        width: 415; height: 10; radius: 5
        color: Theme.faint
        Rectangle {
            width: parent.width * Math.max(0, Math.min((screen.dataPoints.charge || 0) / 100, 1))
            height: parent.height; radius: parent.radius
            color: Theme.green
        }
    }
    Label {
        visible: !screen.test
        x: 72; y: 371
        text: screen.number("energy", 1) === "—" ? "Energy unavailable"
              : screen.number("energy", 1) + " kWh remaining"
        font.pixelSize: 28
    }
    Repeater {
        model: screen.test ? 2 : 0
        delegate: Item {
            required property int index
            x: 72; y: 321 + index * 51
            width: 412; height: 42
            Label {
                text: (parent.index ? "Low" : "High") + "  ·  ID "
                      + screen.number(parent.index ? "lo_id" : "hi_id", 0)
            }
            Label {
                anchors.right: parent.right
                readonly property string val: screen.number(parent.index ? "cell_lo" : "cell_hi", 3)
                text: val === "—" ? val : val + " V"
                color: Theme.text
                font.features: ({ "tnum": 1 })
            }
        }
    }

    Rectangle { x: 552; y: 133; width: 2; height: 282; color: Theme.faint }
    Grid {
        x: 628; y: 136
        columns: 3
        rowSpacing: 23
        columnSpacing: 18
        Reading {
            name: screen.test ? "BMS charge" : "Average temperature"
            field: screen.test ? "bms_soc" : "avg_c"
            unit: screen.test ? "%" : "°C"
            decimals: 2
        }
        Reading {
            name: screen.test ? "Pack voltage" : "Peak temperature"
                  + (screen.dataPoints.sensor === undefined ? "" : "  ·  #" + screen.dataPoints.sensor)
            field: screen.test ? "volts" : "max_c"
            unit: screen.test ? "V" : "°C"
            decimals: 2
        }
        Reading {
            name: screen.test ? "OBD power" : "Battery health"
            field: screen.test ? "kw" : "soh"
            unit: screen.test ? "kW" : "%"
            decimals: 2
        }
        Reading {
            name: screen.test ? "AAOS charge" : "Pack current"
            field: screen.test ? "charge" : "amps"
            unit: screen.test ? "%" : "A"
            decimals: screen.test ? 2 : 1
        }
        Reading {
            name: screen.test ? "Coolant temperature" : "12 V supply"
            field: screen.test ? "coolant_c" : "aux_v"
            unit: screen.test ? "°C" : "V"
        }
        Reading {
            name: "AAOS power"
            field: "aaos_kw"
            unit: "kW"
            decimals: 2
        }
    }
}
