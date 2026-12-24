package top.supergeoff.relais

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/** The colors of the two themes are those of Stack UI. */
class TokensTest {
    /** Android names whose token is named otherwise. The others differ only by `_` for `-`. */
    private val aliases = mapOf(
        "primary_pressed" to "button-primary-bg-hover",
        "secondary" to "button-secondary-bg",
        "secondary_pressed" to "button-secondary-bg-hover",
        "destructive_pressed" to "button-danger-bg-hover",
    )

    /** Colors of this app only, that Stack UI does not define. */
    private val own = setOf("ic_launcher_background", "warning_border", "destructive_border")

    private val tokens: Map<String, JsonElement> =
        Json.parseToJsonElement(javaClass.getResource("/tokens.json")!!.readText())
            .jsonObject.getValue("color").jsonObject.getValue("tokens").jsonArray
            .associate { it.jsonObject.getValue("name").jsonPrimitive.content to it.jsonObject.getValue("value") }

    /** As Android writes it: #AARRGGBB, where the tokens write #RRGGBBAA. */
    private fun color(name: String, theme: String): String {
        val value = tokens.getValue(name)
        val text = (if (value is JsonObject) value.getValue(theme) else value).jsonPrimitive.content
        if (text.startsWith("{")) return color(text.removeSurrounding("{", "}"), theme)
        val hex = text.removePrefix("#").uppercase()
        return "#" + if (hex.length == 8) hex.takeLast(2) + hex.take(6) else hex
    }

    private fun check(file: String, theme: String) {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(file))
            .getElementsByTagName("color")
        val written = (0 until nodes.length).associate {
            nodes.item(it).attributes.getNamedItem("name").nodeValue to nodes.item(it).textContent.trim().uppercase()
        } - own
        val expected = written.keys.associateWith { color(aliases[it] ?: it.replace('_', '-'), theme) }
        assertEquals(19, written.size)
        assertEquals(expected, written)
    }

    @Test
    fun theLightThemeUsesTheTokens() = check("src/main/res/values/theme.xml", "light")

    @Test
    fun theDarkThemeUsesTheTokens() = check("src/main/res/values-night/theme.xml", "dark")
}
