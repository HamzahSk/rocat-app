package app.rocat.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM tests for script button styling: the JSON component parser
 * (`RoCat.render` / layout / group children) and the tolerant
 * variant/icon/width normalisers shared with the `RoCatUI.addButton`
 * bridge. Unknown values must fall back to the legacy defaults
 * (primary / no icon / auto width), never crash or drop the button.
 */
class ScriptUIButtonParserTest {

    private fun button(json: String): ScriptUIComponent.Button =
        parseComponents(json).single() as ScriptUIComponent.Button

    @Test
    fun `button without options keeps legacy defaults`() {
        val b = button("""[{"type":"button","label":"Cari","fn":"doSearch"}]""")
        assertEquals("Cari", b.label)
        assertEquals("doSearch", b.functionName)
        assertEquals("primary", b.variant)
        assertEquals("", b.icon)
        assertEquals("auto", b.width)
    }

    @Test
    fun `button parses variant icon and width`() {
        val b = button(
            """[{"type":"button","label":"Login","fn":"onLogin",""" +
                """"variant":"tonal","icon":"login","width":"half"}]""",
        )
        assertEquals("tonal", b.variant)
        assertEquals("login", b.icon)
        assertEquals("half", b.width)
    }

    @Test
    fun `every documented variant is accepted`() {
        for (variant in listOf(
            "primary", "tonal", "secondary", "outlined", "text",
            "destructive", "destructive-outlined",
        )) {
            assertEquals(variant, normalizeButtonVariant(variant))
        }
    }

    @Test
    fun `unknown values fall back to defaults`() {
        val b = button(
            """[{"type":"button","label":"X","fn":"f","variant":"rainbow",""" +
                """"icon":"rocket","width":"gigantic"}]""",
        )
        assertEquals("primary", b.variant)
        assertEquals("", b.icon)
        assertEquals("auto", b.width)
    }

    @Test
    fun `normalisers are case and whitespace tolerant`() {
        assertEquals("destructive-outlined", normalizeButtonVariant(" Destructive_Outlined "))
        assertEquals("full", normalizeButtonWidth("FULL"))
        assertEquals("half", normalizeButtonWidth(" half "))
        assertEquals("refresh", normalizeButtonIcon("Refresh"))
        assertEquals("primary", normalizeButtonVariant(null))
        assertEquals("primary", normalizeButtonVariant(""))
        assertEquals("auto", normalizeButtonWidth(null))
        assertEquals("", normalizeButtonIcon(null))
    }

    @Test
    fun `button inside layout children keeps its style`() {
        val layout = parseComponents(
            """[{"type":"layout","layout":"column","children":[""" +
                """{"type":"button","label":"Logout","fn":"onLogout",""" +
                """"variant":"destructive-outlined","icon":"logout","width":"half"}]}]""",
        ).single() as ScriptUIComponent.Layout
        val b = layout.children.single() as ScriptUIComponent.Button
        assertEquals("destructive-outlined", b.variant)
        assertEquals("logout", b.icon)
        assertEquals("half", b.width)
    }
}
