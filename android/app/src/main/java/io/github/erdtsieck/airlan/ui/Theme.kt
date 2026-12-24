package io.github.erdtsieck.airlan.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import io.github.erdtsieck.airlan.wfrac.Mode

/**
 * An operating mode's colour in two tones. [fill] is the colour as people know it, for shapes
 * (buttons, dots, bars) and very large text; [ink] is the same hue at the contrast small text
 * needs. What is drawn on a shape in either tone is [AirColors.onFill].
 */
@Immutable
data class ModeColor(val fill: Color, val ink: Color = fill)

/**
 * The palette, shared with the web app: a colour per operating mode (cool blue, heat orange,
 * auto green, dry teal, fan violet) and a neutral grey for "off". ThemeTest holds every
 * combination the screens use to WCAG AA: 4.5:1 for text, 3:1 for icons, shapes and large text.
 */
@Immutable
data class AirColors(
    val bg: Color,
    val card: Color,
    val text: Color,
    val muted: Color,
    val line: Color,
    val cool: ModeColor,
    val heat: ModeColor,
    val auto: ModeColor,
    val dry: ModeColor,
    val fan: ModeColor,
    val off: Color,
    val danger: Color,
    /** Icons and text on a [ModeColor]. */
    val onFill: Color,
) {
    /** Behind the unit tile that is selected. */
    val selectedTile get() = line.copy(alpha = 0.5f).compositeOver(card)

    /** Behind a selected option in a mode's colour, which its label is written in. */
    fun soft(mode: ModeColor) = mode.fill.copy(alpha = 0.12f).compositeOver(card)
}

internal val Light = AirColors(
    bg = Color(0xFFF4F5F7), card = Color.White, text = Color(0xFF16181D), muted = Color(0xFF69707E),
    line = Color(0xFFE3E5EA),
    cool = ModeColor(Color(0xFF1D7FE0), ink = Color(0xFF026CC7)),
    heat = ModeColor(Color(0xFFE8641B), ink = Color(0xFFB84900)),
    auto = ModeColor(Color(0xFF16A34A), ink = Color(0xFF017E35)),
    dry = ModeColor(Color(0xFF0D9488), ink = Color(0xFF017A70)),
    fan = ModeColor(Color(0xFF7C3AED)),
    off = Color(0xFF848B97), danger = Color(0xFFC62828), onFill = Color.White,
)

internal val Dark = AirColors(
    bg = Color(0xFF0F1115), card = Color(0xFF191C22), text = Color(0xFFEEF0F3), muted = Color(0xFF9098A5),
    line = Color(0xFF2A2E36),
    cool = ModeColor(Color(0xFF4EA3FF)),
    heat = ModeColor(Color(0xFFFF8A3D)),
    auto = ModeColor(Color(0xFF4ADE80)),
    dry = ModeColor(Color(0xFF2DD4BF)),
    fan = ModeColor(Color(0xFFA78BFA)),
    off = Color(0xFF686F7C), danger = Color(0xFFFF6B6B), onFill = Color(0xFF0F1115),
)

/** The colour of an operating mode; [AirColors.text] for one this app does not know. */
fun AirColors.of(mode: Mode?): ModeColor = when (mode) {
    Mode.COOL -> cool
    Mode.HEAT -> heat
    Mode.AUTO -> auto
    Mode.DRY -> dry
    Mode.FAN -> fan
    null -> ModeColor(text)
}

val LocalAirColors = staticCompositionLocalOf { Light }

@Composable
fun AirLanTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val c = if (dark) Dark else Light
    // The Material controls (switches, dialogs, the time and date pickers) in the palette too:
    // what is not set here is Material's own purple.
    val scheme = (if (dark) {
        darkColorScheme(primary = c.cool.ink, onPrimary = c.onFill, background = c.bg, surface = c.card, onBackground = c.text, onSurface = c.text, error = c.danger)
    } else {
        lightColorScheme(primary = c.cool.ink, onPrimary = c.onFill, background = c.bg, surface = c.card, onBackground = c.text, onSurface = c.text, error = c.danger)
    }).copy(
        primaryContainer = c.soft(c.cool), onPrimaryContainer = c.cool.ink,
        tertiaryContainer = c.soft(c.cool), onTertiaryContainer = c.cool.ink,
        surfaceContainerHigh = c.card, surfaceContainerHighest = c.line, surfaceTint = c.card,
        onSurfaceVariant = c.muted, outline = c.off, outlineVariant = c.line,
    )
    androidx.compose.runtime.CompositionLocalProvider(LocalAirColors provides c) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
