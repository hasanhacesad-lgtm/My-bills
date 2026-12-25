package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

@Immutable
data class FawateeriExtendedColors(
    val surfaceElevated: Color = SurfaceElevated,
    val surfacePure: Color = SurfacePure,
    val surfaceSubtle: Color = SurfaceSubtle,
    val navSurface: Color = NavObsidian,
    val charcoal: Color = CharcoalSurface,
    val muted: Color = InkMuted,
    val primaryDeep: Color = PrimaryDeep,
    val catGroceries: Color = CategoryGroceries,
    val catCleaning: Color = CategoryCleaning,
    val catTransport: Color = CategoryTransport,
    val catServices: Color = CategoryServices,
    val catClothing: Color = CategoryClothing,
    val catOther: Color = CategoryOther,
)

val LocalFawateeriColors = staticCompositionLocalOf { FawateeriExtendedColors() }

private val FawateeriColorScheme = lightColorScheme(
    primary = VermilionPrimary,
    onPrimary = SurfacePure,
    primaryContainer = SurfaceSubtle,
    onPrimaryContainer = PrimaryDeep,
    secondary = CharcoalSurface,
    onSecondary = SurfacePure,
    secondaryContainer = SurfaceElevated,
    onSecondaryContainer = InkObsidian,
    tertiary = PrimaryDeep,
    onTertiary = SurfacePure,
    background = SurfaceStone,
    onBackground = InkObsidian,
    surface = SurfaceStone,
    onSurface = InkObsidian,
    surfaceVariant = SurfaceElevated,
    onSurfaceVariant = InkSecondary,
    surfaceContainerLowest = SurfacePure,
    surfaceContainerLow = SurfaceElevated,
    surfaceContainer = SurfaceElevated,
    surfaceContainerHigh = SurfaceSubtle,
    outline = OutlineStandard,
    outlineVariant = OutlineSubtle,
    error = VermilionPrimary,
    onError = SurfacePure,
)

private val FawateeriShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

@Composable
fun FawateeriTheme(
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalFawateeriColors provides FawateeriExtendedColors(),
        LocalLayoutDirection provides LayoutDirection.Rtl,
    ) {
        MaterialTheme(
            colorScheme = FawateeriColorScheme,
            typography = FawateeriTypography,
            shapes = FawateeriShapes,
            content = content,
        )
    }
}

object FawateeriThemeExtras {
    val colors: FawateeriExtendedColors
        @Composable
        get() = LocalFawateeriColors.current
}
