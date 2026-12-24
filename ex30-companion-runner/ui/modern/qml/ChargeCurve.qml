import QtQuick
import EX30 1.0

// A session can start anywhere on the SoC axis. Keep its measured samples
// in view and expand the axes to round values as the session progresses.
Item {
    id: chart

    readonly property var samples: vehicle.chargeHistory
    readonly property var limits: {
        let low = 100, high = 0, peak = 160
        for (const sample of samples) {
            low = Math.min(low, sample[0])
            high = Math.max(high, sample[0])
            peak = Math.max(peak, sample[1])
        }
        const start = samples.length ? Math.min(90, Math.max(0, Math.floor(low / 10) * 10)) : 0
        const end = samples.length ? Math.min(100, Math.max(start + 10, Math.ceil(high / 10) * 10)) : 100
        return { start: start, end: end, peak: Math.ceil(peak / 40) * 40 }
    }
    function xPix(soc) { return width * (soc - limits.start) / (limits.end - limits.start) }
    function yPix(kw) { return height * (1 - Math.max(0, kw) / limits.peak) }

    Text {
        y: -26 - baselineOffset
        text: "Charging curve · BMS %"
        font.family: Theme.displayFont
        font.pixelSize: 27
        color: Theme.text
    }
    Text {
        anchors.right: parent.right
        y: -26 - baselineOffset
        text: "AAOS kW"
        font.family: Theme.displayFont
        font.pixelSize: 21
        color: Theme.subtext
    }
    Repeater {
        model: 3
        Rectangle {
            id: grid
            required property int index
            y: index * chart.height / 2
            width: chart.width; height: 1
            color: Theme.hairline

            Text {
                anchors.right: parent.left; anchors.rightMargin: 10
                anchors.verticalCenter: parent.verticalCenter
                text: (2 - grid.index) * chart.limits.peak / 2
                font.family: Theme.displayFont
                font.pixelSize: 17
                color: Theme.subtext
            }
        }
    }
    Repeater {
        model: 3
        Text {
            required property int index
            x: index * chart.width / 2 - width / 2
            y: chart.height + 10
            text: (chart.limits.start + index * (chart.limits.end - chart.limits.start) / 2) + "%"
            font.family: Theme.displayFont
            font.pixelSize: 18
            color: Theme.subtext
        }
    }

    Canvas {
        id: curve
        anchors.fill: parent
        antialiasing: true

        Connections {
            target: chart
            function onSamplesChanged() { curve.requestPaint() }
        }
        Connections {
            target: Theme
            function onGreenChanged() { curve.requestPaint() }
        }
        onVisibleChanged: if (visible) requestPaint()
        onPaint: {
            const ctx = getContext("2d")
            ctx.reset()
            if (chart.samples.length < 2)
                return
            const first = chart.samples[0], last = chart.samples[chart.samples.length - 1]
            ctx.beginPath()
            ctx.moveTo(chart.xPix(first[0]), chart.yPix(first[1]))
            for (let i = 1; i < chart.samples.length; i++) {
                const sample = chart.samples[i]
                ctx.lineTo(chart.xPix(sample[0]), chart.yPix(sample[1]))
            }
            ctx.strokeStyle = Theme.green
            ctx.lineWidth = 4
            ctx.lineJoin = "round"
            ctx.stroke()

            ctx.lineTo(chart.xPix(last[0]), height)
            ctx.lineTo(chart.xPix(first[0]), height)
            ctx.closePath()
            const fill = ctx.createLinearGradient(0, 0, 0, height)
            fill.addColorStop(0, Qt.alpha(Theme.green, 0.3))
            fill.addColorStop(1, Qt.alpha(Theme.green, 0.01))
            ctx.fillStyle = fill
            ctx.fill()
        }
    }
    Rectangle {
        readonly property var last: chart.samples.length ? chart.samples[chart.samples.length - 1] : null
        visible: last !== null
        width: 10; height: 10; radius: 5
        x: (last ? chart.xPix(last[0]) : 0) - radius
        y: (last ? chart.yPix(last[1]) : 0) - radius
        color: Theme.green
    }
}
