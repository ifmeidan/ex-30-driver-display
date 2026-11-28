import QtQuick
import EX30 1.0

Rectangle {
    id: loading
    property bool active: false
    signal ready()

    visible: active
    color: "#0c1416"
    readonly property bool obdOk: vehicle.obdState === "connected"
    property bool minimumElapsed: false
    onActiveChanged: minimumElapsed = false

    // Both links can finish in either order. Always leave this screen after 30 seconds.
    function advanceIfReady() {
        if (active && minimumElapsed && obdOk && vehicle.aaosConnected)
            ready()
    }

    Timer {
        interval: 1400
        running: loading.active
        onTriggered: {
            loading.minimumElapsed = true
            loading.advanceIfReady()
        }
    }
    Timer {
        interval: 30000
        running: loading.active
        onTriggered: loading.ready()
    }
    onObdOkChanged: advanceIfReady()
    Connections {
        target: vehicle
        function onAaosConnectedChanged() { loading.advanceIfReady() }
    }

    Text {
        x: 170
        y: 245 - baselineOffset
        text: "Connections"
        font.family: Theme.displayFont
        font.pixelSize: 83
        color: "#e7ece8"
    }
    Rectangle { x: 818; y: 124; width: 2; height: 229; color: "#304042" }
    StatusRow {
        x: 942
        y: 159
        title: "Vehicle data"
        status: loading.obdOk ? "OBD connected"
                              : (vehicle.obdState === "failed" ? "OBD offline" : "Waiting for OBD")
        connected: loading.obdOk
    }
    Rectangle { x: 942; y: 228; width: 718; height: 1; color: "#304042" }
    StatusRow {
        x: 942
        y: 258
        title: "Cabin link"
        status: vehicle.aaosConnected ? "AAOS connected" : "Waiting for AAOS"
        connected: vehicle.aaosConnected
    }
}
