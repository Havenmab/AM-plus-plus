package dev.amenhancer.module.hook

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import io.github.neoruaa.glasmio.icons.GlasmioIconResolver

internal val TopBarActionIcon.systemName: String
    get() = when (this) {
        TopBarActionIcon.Back -> "chevron.backward"
        TopBarActionIcon.More -> "ellipsis"
        TopBarActionIcon.Share -> "square.and.arrow.up"
        TopBarActionIcon.List -> "list.bullet"
        TopBarActionIcon.Grid -> "square.grid.2x2"
        TopBarActionIcon.Filter -> "line.3.horizontal.decrease"
        TopBarActionIcon.Sort -> "arrow.up.arrow.down"
        TopBarActionIcon.Copy -> "doc.on.doc"
        TopBarActionIcon.Add -> "plus"
        TopBarActionIcon.Favorite -> "star"
        TopBarActionIcon.Download -> "arrow.down.circle"
        TopBarActionIcon.Remove -> "trash"
        TopBarActionIcon.Edit -> "pencil"
        TopBarActionIcon.Collaborate -> "person.badge.plus"
        TopBarActionIcon.Pin -> "pin"
        TopBarActionIcon.Search -> "magnifyingglass"
        TopBarActionIcon.Check -> "checkmark"
        TopBarActionIcon.Sidebar -> "sidebar.left"
        TopBarActionIcon.Settings -> "gearshape"
        TopBarActionIcon.Account -> "person.crop.circle"
        TopBarActionIcon.NewPlaylist -> "text.badge.plus"
    }

/** Vector fallbacks for the toolbar's SF Symbol names when no symbol typeface is supplied. */
internal object TopBarSymbols : GlasmioIconResolver {
    private val paths = mapOf(
        "chevron.backward" to "M14.5 5 L7.5 12 L14.5 19",
        "ellipsis" to "M5 12 h.01 M12 12 h.01 M19 12 h.01",
        "square.and.arrow.up" to
            "M12 14 V2.5 M8.5 6 L12 2.5 L15.5 6 M8 8 H6.5 Q4.5 8 4.5 10 V19 Q4.5 21 6.5 21 H17.5 Q19.5 21 19.5 19 V10 Q19.5 8 17.5 8 H16",
        "list.bullet" to "M5 6 h.01 M5 12 h.01 M5 18 h.01 M9 6 H20 M9 12 H20 M9 18 H20",
        "square.grid.2x2" to
            "M5 4 H9 Q10 4 10 5 V9 Q10 10 9 10 H5 Q4 10 4 9 V5 Q4 4 5 4 Z M15 4 H19 Q20 4 20 5 V9 Q20 10 19 10 H15 Q14 10 14 9 V5 Q14 4 15 4 Z M5 14 H9 Q10 14 10 15 V19 Q10 20 9 20 H5 Q4 20 4 19 V15 Q4 14 5 14 Z M15 14 H19 Q20 14 20 15 V19 Q20 20 19 20 H15 Q14 20 14 19 V15 Q14 14 15 14 Z",
        "line.3.horizontal.decrease" to "M3.5 6.5 H20.5 M6.5 12 H17.5 M9.5 17.5 H14.5",
        "arrow.up.arrow.down" to "M8 19 V5 M4.5 8.5 L8 5 L11.5 8.5 M16 5 V19 M12.5 15.5 L16 19 L19.5 15.5",
        "doc.on.doc" to "M8 8 V4 H15 L20 9 V17 H16 M15 4 V9 H20 M4 8 H11 L16 13 V21 H4 Z M11 8 V13 H16",
        "plus" to "M12 4.5 V19.5 M4.5 12 H19.5",
        "star" to "M12 3 L14.8 8.8 L21.1 9.7 L16.5 14.2 L17.6 20.5 L12 17.5 L6.4 20.5 L7.5 14.2 L2.9 9.7 L9.2 8.8 Z",
        "arrow.down.circle" to "M21 12 A9 9 0 1 1 3 12 A9 9 0 1 1 21 12 Z M12 7.5 V16 M8.5 12.5 L12 16 L15.5 12.5",
        "trash" to "M4 6 H20 M9 6 V3.5 H15 V6 M6 6 L7 20 H17 L18 6 M10 9.5 V16.5 M14 9.5 V16.5",
        "pencil" to "M4 16.5 L15.5 5 L19 8.5 L7.5 20 L3 21 Z M12.5 8 L16 11.5 M15.5 5 L17 3.5 Q18 2.5 19 3.5 L20.5 5 Q21.5 6 20.5 7 L19 8.5",
        "person.badge.plus" to "M14 8.5 A4 4 0 1 1 6 8.5 A4 4 0 1 1 14 8.5 Z M3.5 20 V18 C3.5 12.5 16.5 12.5 16.5 18 V20 Z M18.5 6 V12 M15.5 9 H21.5",
        "pin" to "M10 14 L4 20 M7.5 10 L14.5 17 L15.5 14.5 L14.5 11.5 L18 8 L20 7 L17 4 L14 1.5 L13 3.5 L9.5 7 L6.5 6 L4 7 Z",
        "magnifyingglass" to "M16.5 10 A6.5 6.5 0 1 1 3.5 10 A6.5 6.5 0 1 1 16.5 10 Z M14.6 14.6 L21 21",
        "checkmark" to "M4.5 12.5 L9.5 17.5 L19.5 6.5",
        "sidebar.left" to "M5 5 H19 Q21 5 21 7 V17 Q21 19 19 19 H5 Q3 19 3 17 V7 Q3 5 5 5 Z M9 5 V19",
        "gearshape" to "M10 3 H14 L14.7 5.7 L17 7 L19.8 6.3 L21.8 9.7 L19.8 11.7 V12.3 L21.8 14.3 L19.8 17.7 L17 17 L14.7 18.3 L14 21 H10 L9.3 18.3 L7 17 L4.2 17.7 L2.2 14.3 L4.2 12.3 V11.7 L2.2 9.7 L4.2 6.3 L7 7 L9.3 5.7 Z M15 12 A3 3 0 1 1 9 12 A3 3 0 1 1 15 12 Z",
        "person.crop.circle" to "M21 12 A9 9 0 1 1 3 12 A9 9 0 1 1 21 12 Z M15 9 A3 3 0 1 1 9 9 A3 3 0 1 1 15 9 Z M6 18 Q7.5 14 12 14 Q16.5 14 18 18",
        "text.badge.plus" to "M3.5 5.5 H20.5 M3.5 11 H12 M3.5 16.5 H10 M17.5 11.5 V20.5 M13 16 H22",
    )

    private val vectors = mutableMapOf<String, ImageVector>()

    override fun resolve(systemName: String): ImageVector? {
        val path = paths[systemName] ?: return null
        return vectors.getOrPut(systemName) {
            val stroke = when (systemName) {
                "ellipsis" -> 3.1f
                "chevron.backward" -> 2.3f
                "checkmark" -> 2.2f
                else -> 1.75f
            }
            ImageVector.Builder(
                name = systemName,
                defaultWidth = 24.dp,
                defaultHeight = 24.dp,
                viewportWidth = 24f,
                viewportHeight = 24f,
                autoMirror = systemName == "chevron.backward",
            ).addPath(
                pathData = PathParser().parsePathString(path).toNodes(),
                stroke = SolidColor(Color.Black),
                strokeLineWidth = stroke,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ).build()
        }
    }
}
