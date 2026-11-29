import QtQuick
import QtQuick.Shapes
import EX30 1.0

Item {
    id: icon
    required property string kind
    property color ink: Theme.subtext
    implicitWidth: 36
    implicitHeight: 36

    // All marks share a 40-unit grid. One heat glyph is used for both the
    // ordinary pack temperature reading and its elevated/critical alerts.
    Shape {
        width: 40
        height: 40
        scale: Math.min(icon.width, icon.height) / 40
        x: (icon.width - width * scale) / 2
        y: (icon.height - height * scale) / 2
        transformOrigin: Item.TopLeft
        ShapePath {
            strokeColor: icon.ink
            strokeWidth: 2.7
            fillColor: "transparent"
            capStyle: ShapePath.RoundCap
            joinStyle: ShapePath.RoundJoin
            PathSvg {
                path: {
                    switch (icon.kind) {
                    case "batteryHeat":
                        return "M5 19h26a3 3 0 0 1 3 3v11a3 3 0 0 1-3 3H5a3 3 0 0 1-3-3V22a3 3 0 0 1 3-3Z M37 24v7 M10 14c-4-4 4-5 0-10 M18 14c-4-4 4-5 0-10 M26 14c-4-4 4-5 0-10"
                    case "outside":
                        return "M10 21V8a4 4 0 0 1 8 0v13a9 9 0 1 1-8 0Z M14 13v15 M12 28h4 M24 8h12 M24 14h8"
                    case "efficiency":
                        return "M4 29a16 16 0 1 1 32 0 M20 27l8-10 M8 24l3 1 M19 12v4 M32 18l-3 2 M18.5 27a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0-3 0"
                    case "plug":
                        return "M9 4v6m9-6v6 M6 11h15v4a7.5 7.5 0 0 1-15 0Z M14 23v4q0 5 5 5h5q4 0 4-4v-5q0-4 4-4h3"
                    default:
                        return ""
                    }
                }
            }
        }
    }
}
