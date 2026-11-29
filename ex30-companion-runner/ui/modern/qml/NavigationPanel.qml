import QtQuick
import EX30 1.0

Item {
    id: panel
    objectName: "navigationPanel"

    readonly property var cue: vehicle.guidance
    readonly property bool hasArt: cue.artwork > 0
    readonly property string headline: cue.street ? cue.title : ""
    readonly property string road: cue.street || cue.title
    readonly property string details: (cue.details || []).join("\n")
    readonly property int roadSize: headline ? 40 : !cue.street && cue.title && !hasArt ? 72 : 47
    readonly property bool compact: details.length > 0 || roadMeasure.advanceWidth > panel.width * 1.5
    readonly property int artSize: compact ? 70 : 106

    TextMetrics { id: headMeasure; font.family: Theme.displayFont; font.pixelSize: panel.compact ? 53 : 79; text: panel.headline }
    TextMetrics { id: roadMeasure; font.family: Theme.displayFont; font.pixelSize: panel.roadSize; text: panel.road }
    TextMetrics { id: summaryMeasure; font.family: Theme.displayFont; font.pixelSize: 28; text: panel.cue.summary }

    // Measure the natural wrapped height first, then fit to the space left
    // between the turn artwork and the notification's trip details.
    Text {
        id: wrappedRoad
        visible: false
        width: block.width
        text: panel.road
        textFormat: Text.PlainText
        font.family: Theme.displayFont
        font.pixelSize: panel.roadSize
        wrapMode: Text.Wrap
    }
    Column {
        id: block
        anchors.right: parent.right
        anchors.verticalCenter: parent.verticalCenter
        width: panel.details ? panel.width : Math.min(panel.width, Math.ceil(Math.max(
            (panel.hasArt ? panel.artSize + (panel.headline ? 17 : 0) : 0) + headMeasure.advanceWidth,
            roadMeasure.advanceWidth, summaryMeasure.advanceWidth)))
        spacing: 5

        Item {
            id: header
            width: block.width
            visible: panel.hasArt || !!panel.headline
            height: visible ? Math.max(panel.hasArt ? panel.artSize : 0, panel.headline ? Math.ceil(headMeasure.height) : 0) : 0
            Image {
                objectName: "mapsArtwork"
                visible: panel.hasArt
                width: panel.artSize
                height: panel.artSize
                anchors.verticalCenter: parent.verticalCenter
                source: panel.hasArt ? "image://maps/" + panel.cue.artwork + (Theme.day ? "/day" : "/night") : ""
                cache: false
                smooth: true
                fillMode: Image.PreserveAspectFit
            }
            Text {
                id: primary
                objectName: "guidanceHeadline"
                x: panel.hasArt ? panel.artSize + 17 : 0
                anchors.verticalCenter: parent.verticalCenter
                width: Math.max(0, parent.width - x)
                visible: !!text
                text: panel.headline
                textFormat: Text.PlainText
                color: Theme.text
                font.family: Theme.displayFont
                font.pixelSize: panel.compact ? 53 : 79
                minimumPixelSize: 28
                fontSizeMode: Text.HorizontalFit
                elide: Text.ElideRight
            }
        }
        Text {
            objectName: "guidanceStreet"
            width: block.width
            visible: !!text
            height: Math.max(0, Math.min(wrappedRoad.implicitHeight, panel.height
                - (header.visible ? header.height + block.spacing : 0)
                - (summary.visible ? summary.height + block.spacing : 0)
                - (extra.visible ? extra.height + block.spacing : 0)))
            text: panel.road
            textFormat: Text.PlainText
            color: Theme.text
            font.family: Theme.displayFont
            font.pixelSize: panel.roadSize
            minimumPixelSize: 26
            fontSizeMode: Text.Fit
            wrapMode: Text.Wrap
            elide: Text.ElideRight
            verticalAlignment: Text.AlignVCenter
        }
        Text {
            id: extra
            objectName: "guidanceDetails"
            width: block.width
            visible: !!text
            text: panel.details
            textFormat: Text.PlainText
            color: Theme.text
            font.family: Theme.displayFont
            font.pixelSize: 26
            minimumPixelSize: 22
            fontSizeMode: Text.HorizontalFit
            elide: Text.ElideRight
        }
        Text {
            id: summary
            objectName: "guidanceSummary"
            width: block.width
            visible: !!text
            text: panel.cue.summary
            textFormat: Text.PlainText
            color: Theme.subtext
            font.family: Theme.displayFont
            font.pixelSize: 28
            minimumPixelSize: 22
            fontSizeMode: Text.HorizontalFit
            elide: Text.ElideRight
        }
    }
}
