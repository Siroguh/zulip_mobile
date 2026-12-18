package chat.rill.android.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.rill.android.R

// Adapted from OpenCode Mobile's BrandPalette, OpenCodeShapes and OpenCodeTypography.
private val light = lightColorScheme(
    primary = Color(0xff161616), onPrimary = Color.White,
    surface = Color.White, onSurface = Color(0xff161616),
    surfaceContainer = Color(0xfffafafa), surfaceContainerHigh = Color(0xfff2f2f2),
    surfaceContainerHighest = Color(0xffeeeeee), onSurfaceVariant = Color(0xff5c5c5c),
    outline = Color(0xffcccccc), outlineVariant = Color(0xffe6e6e6),
    secondary = Color(0xff3a5bf6), error = Color(0xffb82d35),
)
private val dark = darkColorScheme(
    primary = Color(0xffededed), onPrimary = Color(0xff161616),
    surface = Color(0xff161616), onSurface = Color(0xffededed),
    surfaceContainer = Color(0xff1c1c1c), surfaceContainerHigh = Color(0xff2e2e2e),
    surfaceContainerHighest = Color(0xff3a3a3a), onSurfaceVariant = Color(0xffaeaeae),
    outline = Color(0xff454545), outlineVariant = Color(0xff2d2d2d),
    secondary = Color(0xffa2bcff), error = Color(0xfff17471),
)

private val inter = FontFamily(listOf(
    FontWeight.Normal to 440, FontWeight.Medium to 530,
    FontWeight.SemiBold to 600, FontWeight.Bold to 670,
).map { (weight, axis) ->
    Font(R.font.inter, weight, variationSettings = FontVariation.Settings(FontVariation.weight(axis)))
})
val mono = FontFamily(Font(R.font.openmono_regular), Font(R.font.openmono_bold, FontWeight.Bold))

private fun text(size: Int, line: Int, weight: FontWeight = FontWeight.Normal, tracking: Double = 0.0) =
    TextStyle(fontFamily = inter, fontWeight = weight, fontSize = size.sp, lineHeight = line.sp, letterSpacing = tracking.sp)

private val typography = Typography(
    headlineLarge = text(24, 30, FontWeight.Medium, -0.32),
    headlineMedium = text(20, 26, FontWeight.Medium, -0.32),
    titleLarge = text(18, 24, FontWeight.Medium, -0.16),
    titleMedium = text(16, 22, FontWeight.Medium, -0.16),
    titleSmall = text(14, 20, FontWeight.Medium),
    bodyLarge = text(15, 23), bodyMedium = text(14, 20), bodySmall = text(13, 18),
    labelLarge = text(15, 21, FontWeight.SemiBold), labelMedium = text(13, 18, FontWeight.Medium),
    labelSmall = text(12, 16, FontWeight.Medium),
)
private val shapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp), small = RoundedCornerShape(6.dp),
    medium = RoundedCornerShape(8.dp), large = RoundedCornerShape(10.dp),
    extraLarge = RoundedCornerShape(16.dp),
)

val palette @Composable get() = MaterialTheme.colorScheme
val type @Composable get() = MaterialTheme.typography
val control @Composable get() = MaterialTheme.shapes.medium

@Composable
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
fun RillTheme(content: @Composable () -> Unit) {
    MaterialExpressiveTheme(colorScheme = if (isSystemInDarkTheme()) dark else light, typography = typography, shapes = shapes) {
        Surface(color = palette.surface) { ProvideTextStyle(type.bodyLarge, content) }
    }
}
