import QtQuick
import EX30 1.0

// The whole block ends on the right guide. Text and original Maps artwork
// keep their natural reading order inside it, including text-only updates.
Item {
    id: panel
    objectName: "navigationPanel"

    readonly property var cue: vehicle.guidance
    readonly property bool hasArt: cue.artwork > 0
    readonly property bool stacked: hasArt && !cue.title && !!cue.street
    readonly property string headline: cue.title || cue.street || cue.summary
    readonly property string road: cue.title ? cue.street : ""
    readonly property string summary: cue.summary !== headline ? cue.summary : ""
    readonly property int artSize: 106
    readonly property int headlineSize: stacked ? 47 : road || summary ? 79 : 72
    readonly property int indent: hasArt && headline && !stacked ? artSize + 17 : 0

    TextMetrics { id: headWidth; font.family: Theme.displayFont; font.pixelSize: panel.headlineSize; text: panel.headline }
    TextMetrics { id: roadWidth; font.family: Theme.displayFont; font.pixelSize: 40; text: panel.road }
    TextMetrics { id: summaryWidth; font.family: Theme.displayFont; font.pixelSize: 28; text: panel.summary }

    Column {
        id: block
        anchors.right: parent.right
        anchors.verticalCenter: parent.verticalCenter
        width: Math.min(panel.width, Math.ceil(Math.max(
            panel.hasArt ? panel.artSize : 0,
            panel.indent + headWidth.advanceWidth, roadWidth.advanceWidth, summaryWidth.advanceWidth)))
        spacing: 7

        Item {
            width: block.width
            height: panel.stacked ? panel.artSize + 7 + primary.implicitHeight
                                  : Math.max(primary.implicitHeight, panel.hasArt ? panel.artSize : 0)

            Image {
                objectName: "mapsArtwork"
                visible: panel.hasArt
                width: panel.artSize
                height: panel.artSize
                y: panel.stacked ? 0 : (parent.height - height) / 2
                source: panel.hasArt ? "image://maps/" + panel.cue.artwork + (Theme.day ? "/day" : "/night") : ""
                cache: false
                smooth: true
                fillMode: Image.PreserveAspectFit
            }
            Text {
                id: primary
                objectName: "guidanceHeadline"
                x: panel.indent
                y: panel.stacked ? panel.artSize + 7 : (parent.height - height) / 2
                width: Math.max(0, parent.width - x)
                text: panel.headline
                textFormat: Text.PlainText
                color: Theme.text
                font.family: Theme.displayFont
                font.pixelSize: panel.headlineSize
                minimumPixelSize: panel.stacked ? 34 : 36
                fontSizeMode: panel.stacked ? Text.FixedSize : Text.HorizontalFit
                wrapMode: panel.stacked ? Text.WordWrap : Text.NoWrap
                maximumLineCount: panel.stacked ? 2 : 1
                elide: Text.ElideRight
            }
        }
        Text {
            objectName: "guidanceStreet"
            width: block.width
            visible: text.length > 0
            text: panel.road
            textFormat: Text.PlainText
            color: Theme.text
            font.family: Theme.displayFont
            font.pixelSize: 40
            wrapMode: Text.Wrap
            maximumLineCount: 2
            elide: Text.ElideRight
        }
        Text {
            objectName: "guidanceSummary"
            width: block.width
            visible: text.length > 0
            text: panel.summary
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
