import QtQuick
import EX30 1.0

// Scene root. The 1920x480 design canvas lives inside whatever window the
// host gives us: rotated -90° into the 480x1920 Pi window (matching the
// legacy RotatedView mapping), or scaled-to-fit unrotated for the Mac demo.
Item {
    id: root
    focus: true

    // boot → loading → dash
    property string phase: uiSkipBoot ? "dash" : "boot"
    property bool showBattery: true
    readonly property bool batteryAllowed: phase === "dash" && vehicle.batteryMode !== ""
                                            && !dash.heatCritical

    Component.onCompleted: {
        if (uiFontFamily && uiFontFamily.length > 0)
            Theme.sans = uiFontFamily
        if (uiDisplayFont) Theme.displayFont = uiDisplayFont
    }

    // Boot and loading are always cinematic-dark; the dash follows the car.
    Binding {
        target: Theme
        property: "day"
        value: vehicle.isDay && root.phase === "dash"
    }

    Keys.onPressed: (event) => {
        if (root.batteryAllowed && event.key === Qt.Key_B && !event.isAutoRepeat) {
            root.showBattery = !root.showBattery
            event.accepted = true
            return
        }
        if (event.key === Qt.Key_Space && root.phase !== "dash") {
            root.phase = (root.phase === "boot") ? "loading" : "dash"
            event.accepted = true
            return
        }
        if (typeof bench !== "undefined" && bench)
            bench.key(event.key, event.text)
    }

    Rectangle {
        anchors.fill: parent
        color: root.phase === "dash" ? Theme.bg : Theme.bootBg
        Behavior on color { ColorAnimation { duration: 500 } }
    }

    Item {
        id: canvas
        width: 1920
        height: 480
        anchors.centerIn: parent
        rotation: uiRotated ? -90 : 0
        scale: uiRotated
               ? Math.min(root.height / canvas.width, root.width / canvas.height)
               : Math.min(root.width / canvas.width, root.height / canvas.height)

        BootSplash {
            anchors.fill: parent
            active: root.phase === "boot"
            onFinished: if (root.phase === "boot") root.phase = "loading"
        }

        LoadingScreen {
            anchors.fill: parent
            active: root.phase === "loading"
            onReady: if (root.phase === "loading") root.phase = "dash"
        }

        // ── Dashboard ────────────────────────────────────────────────
        Item {
            id: dash
            anchors.fill: parent
            // Design alert levels for the measured high-voltage pack temperature.
            readonly property bool heatElevated: vehicle.batteryTempAvailable && vehicle.batteryTemp > 50
            readonly property bool heatCritical: vehicle.batteryTempAvailable && vehicle.batteryTemp > 60
            readonly property bool awake: root.phase === "dash"
            opacity: awake ? 1 : 0
            visible: opacity > 0.001
            Behavior on opacity {
                NumberAnimation { duration: 600; easing.type: Easing.OutCubic }
            }

            DriveScreen {
                anchors.fill: parent
                clockBottom: corner.y + corner.height
                footerTop: footer.y
                criticalHeat: dash.heatCritical
                opacity: vehicle.isCharging ? 0 : 1
                visible: opacity > 0.001
                Behavior on opacity { NumberAnimation { duration: 350 } }
            }

            ChargingScreen {
                anchors.fill: parent
                criticalHeat: dash.heatCritical
                awake: dash.awake && vehicle.isCharging
                opacity: vehicle.isCharging ? 1 : 0
                visible: opacity > 0.001
                Behavior on opacity { NumberAnimation { duration: 350 } }
            }

            BatteryWarning { visible: dash.heatCritical }

            InfoCorner {
                id: corner
                anchors.right: parent.right
                anchors.rightMargin: Theme.sideInset
                anchors.top: parent.top
                anchors.topMargin: 14
                heatElevated: dash.heatElevated
                heatCritical: dash.heatCritical
            }

            Row {
                x: 340; y: 27
                spacing: 24
                LinkBadge {
                    visible: vehicle.obdState !== "connected"
                    label: vehicle.obdState === "failed" ? "OBD OFFLINE" : "OBD WAITING"
                }
                LinkBadge {
                    visible: !vehicle.aaosConnected
                    label: vehicle.aaosEverSeen ? "AAOS OFFLINE" : "AAOS WAITING"
                }
            }
            DriveFooter {
                id: footer
                anchors.left: parent.left
                anchors.right: parent.right
                anchors.bottom: parent.bottom
            }

            BlindSpotGlow { side: -1; active: vehicle.blindLeft }
            BlindSpotGlow { side: 1;  active: vehicle.blindRight }

            Loader {
                anchors.fill: parent
                active: root.batteryAllowed && root.showBattery
                source: "BatteryScreen.qml"
            }
            TapHandler {
                enabled: root.batteryAllowed
                onTapped: root.showBattery = !root.showBattery
            }
        }
    }

    // Parking standby: pure black over everything. The supervisor also cuts
    // the backlight when it can; this is the guaranteed software layer.
    Rectangle {
        anchors.fill: parent
        z: 100
        color: "black"
        opacity: vehicle.obdState === "standby" ? 1 : 0
        visible: opacity > 0.001
        Behavior on opacity { NumberAnimation { duration: 800 } }
    }
}
