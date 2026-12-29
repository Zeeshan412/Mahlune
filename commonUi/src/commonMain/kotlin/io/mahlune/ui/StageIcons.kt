package io.mahlune.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** Icons of the phone's player that Material lacks. */
internal object StageIcons {
    /** A speech bubble with a quote in it. */
    val Lyrics: ImageVector by lazy {
        icon(
            "Lyrics",
            outline = "M6,3.6 H18 A3,3 0 0 1 21,6.6 V14 A3,3 0 0 1 18,17 H11.5 L7.6,20.4 V17 H6 A3,3 0 0 1 3,14 V6.6 A3,3 0 0 1 6,3.6 Z",
            solid = quote(7.4f) + quote(12.5f),
        )
    }

    /** Sound rings over a triangle. */
    val AirPlay: ImageVector by lazy {
        icon(
            "AirPlay",
            outline = "M6.3,18.2 A9,9 0 1 1 17.7,18.2 M8.1,14.9 A5.6,5.6 0 1 1 15.9,14.9 M10.3,12.1 A2.3,2.3 0 1 1 13.7,12.1",
            solid = "M12,14 L17,20.6 H7 Z",
        )
    }

    private fun quote(x: Float) = "M${x + 1.8f},8 A1.8,1.8 0 1 0 ${x + 1.9f},11.5 Q${x + 1.7f},12.5 ${x + 0.6f},13 L${x + 1.1f},13.7 Q${x + 3.6f},12.7 ${x + 3.6f},9.8 A1.8,1.8 0 0 0 ${x + 1.8f},8 Z "

    private fun icon(name: String, outline: String, solid: String): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .addPath(
                addPathNodes(outline),
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.6f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
            .addPath(addPathNodes(solid), fill = SolidColor(Color.Black))
            .build()
}
