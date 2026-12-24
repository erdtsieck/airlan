package io.github.erdtsieck.airlan.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WCAG AA for everything the screens draw in the palette: 4.5:1 for text, 3:1 for icons, shapes and large text. */
class ThemeTest {
    private val themes = mapOf("light" to Light, "dark" to Dark)

    private fun AirColors.modes() = mapOf("cool" to cool, "heat" to heat, "auto" to auto, "dry" to dry, "fan" to fan)

    private fun contrast(a: Color, b: Color): Float {
        val (light, dark) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (light + 0.05f) / (dark + 0.05f)
    }

    private fun check(what: String, foreground: Color, background: Color, minimum: Float) {
        val ratio = contrast(foreground, background)
        assertTrue("$what: %.2f:1, needs $minimum:1".format(ratio), ratio >= minimum)
    }

    @Test
    fun `text is readable on every surface it is on`() {
        for ((theme, c) in themes) {
            val surfaces = mapOf("page" to c.bg, "card" to c.card, "selected tile" to c.selectedTile)
            for ((surface, background) in surfaces) {
                check("$theme text on $surface", c.text, background, TEXT)
                for ((mode, color) in c.modes()) check("$theme $mode ink on $surface", color.ink, background, TEXT)
            }
            for ((surface, background) in surfaces - "selected tile") {
                check("$theme muted on $surface", c.muted, background, TEXT)
                check("$theme danger on $surface", c.danger, background, TEXT)
            }
            // The primary buttons: the page's colour on the text's.
            check("$theme primary button", c.bg, c.text, TEXT)
        }
    }

    @Test
    fun `a selected option is readable in its mode's colour`() {
        for ((theme, c) in themes) for ((mode, color) in c.modes()) {
            check("$theme $mode ink on its soft tone", color.ink, c.soft(color), TEXT)
            check("$theme label on $mode ink", c.onFill, color.ink, TEXT)
        }
    }

    @Test
    fun `shapes and icons in a mode's colour stand out`() {
        for ((theme, c) in themes) {
            for ((mode, color) in c.modes()) {
                check("$theme icon on $mode", c.onFill, color.fill, SHAPE)
                // The dot on a tile keeps its edge on the selected tile's grey too, where the
                // temperature beside it says the same in ink.
                check("$theme $mode on card", color.fill, c.card, SHAPE)
            }
            check("$theme off on card", c.off, c.card, SHAPE)
            check("$theme off on selected tile", c.off, c.selectedTile, SHAPE)
            check("$theme power icon while off", c.text, c.line, SHAPE)
        }
    }

    /** The web app has the same palette, as custom properties in public/index.html. */
    @Test
    fun `the web app uses the same colours`() {
        val html = File(System.getProperty("airlan.fixtures"), "../../public/index.html").readText()
        val (light, dark) = Regex(""":root \{(.*?)}""", RegexOption.DOT_MATCHES_ALL).findAll(html).take(2).map { root ->
            val css = Regex("""--([\w-]+): ([^;]+);""").findAll(root.groupValues[1]).associate { it.groupValues[1] to it.groupValues[2] }
            // A property may refer to another: --cool-ink: var(--cool).
            css.mapValues { (_, value) -> css[value.removeSurrounding("var(--", ")")] ?: value }
        }.toList()
        for ((name, theme) in listOf("light" to (Light to light), "dark" to (Dark to dark))) {
            val (c, css) = theme
            val expected = mapOf("bg" to c.bg, "card" to c.card, "text" to c.text, "muted" to c.muted, "line" to c.line, "off" to c.off, "danger" to c.danger, "on-fill" to c.onFill) +
                c.modes().flatMap { (mode, color) -> listOf(mode to color.fill, "$mode-ink" to color.ink) }
            for ((property, color) in expected) assertEquals("$name --$property", "#%06x".format(color.toArgb() and 0xFFFFFF), css[property])
        }
    }

    private companion object {
        const val TEXT = 4.5f
        const val SHAPE = 3f
    }
}
