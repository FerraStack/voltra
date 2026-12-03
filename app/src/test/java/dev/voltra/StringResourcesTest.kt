package dev.voltra

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * Guards the string resources against the display bugs found in the 2026-12 interface audit:
 * literal "%%" shown by strings that are never formatted, translations that drift from English,
 * and a hint under the Voltage card that read like the Current metric.
 */
class StringResourcesTest {
    private data class Entry(val text: String, val translatable: Boolean, val formatted: Boolean)

    private val placeholder = Regex("%(\\d+\\$)?[-+#0 ,(]*\\d*(\\.\\d+)?[sdfxX]")

    private fun load(locale: String): Map<String, Entry> {
        val candidates = listOf(
            File("src/main/res/$locale/strings.xml"),
            File("app/src/main/res/$locale/strings.xml"),
        )
        val file = candidates.firstOrNull { it.isFile } ?: error("strings.xml for $locale not found")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        return (0 until nodes.length).associate { index ->
            val node = nodes.item(index) as Element
            node.getAttribute("name") to Entry(
                text = node.textContent,
                translatable = node.getAttribute("translatable") != "false",
                formatted = node.getAttribute("formatted") != "false",
            )
        }
    }

    private val english = load("values")
    private val russian = load("values-ru")

    /** The conversion letters of each placeholder, in order-independent form. */
    private fun conversions(text: String): List<Char> =
        placeholder.findAll(text).map { it.value.last() }.sorted().toList()

    @Test
    fun percentEscapesAreOnlyUsedByStringsThatAreFormatted() {
        // Resources.getString(id) without arguments does not run String.format, so a "%%" in a
        // string that is read that way is shown to the user as two percent signs.
        for ((locale, strings) in listOf("en" to english, "ru" to russian)) {
            for ((name, entry) in strings) {
                if (!entry.text.contains("%%")) continue
                assertTrue("$locale/$name escapes %% but is marked formatted=false", entry.formatted)
                assertTrue(
                    "$locale/$name escapes %% but has no format argument, so it would display '%%'",
                    placeholder.containsMatchIn(entry.text),
                )
            }
        }
    }

    @Test
    fun unformattedStringsDoNotEscapePercentSigns() {
        for ((locale, strings) in listOf("en" to english, "ru" to russian)) {
            for ((name, entry) in strings) {
                if (!entry.formatted) assertTrue("$locale/$name must use a single %", !entry.text.contains("%%"))
            }
        }
    }

    @Test
    fun everyTranslatableEnglishStringHasARussianTranslationAndViceVersa() {
        val translatable = english.filterValues { it.translatable }.keys
        assertEquals("Missing in values-ru", emptySet<String>(), translatable - russian.keys)
        assertEquals("Only in values-ru", emptySet<String>(), russian.keys - english.keys)
    }

    @Test
    fun translationsKeepTheSamePlaceholdersAsEnglish() {
        for ((name, ru) in russian) {
            val en = english[name] ?: continue
            if (!en.formatted && !ru.formatted) continue
            assertEquals(
                "Placeholders of $name differ between en and ru",
                conversions(en.text),
                conversions(ru.text),
            )
        }
    }

    @Test
    fun voltageCardHintDoesNotReadAsTheCurrentMetric() {
        assertNotEquals(english.getValue("metric_current").text, english.getValue("metric_voltage_hint").text)
        assertNotEquals(russian.getValue("metric_current").text, russian.getValue("metric_voltage_hint").text)
    }

    @Test
    fun temperatureResetCopyUsesAnOffsetBelowTheThresholdInBothLanguages() {
        val en = english.getValue("settings_temp_alert_desc").text
        val ru = russian.getValue("settings_temp_alert_desc").text
        assertTrue(en.contains("2 °C (3.6 °F) below the threshold"))
        assertTrue(ru.contains("2 °C (3,6 °F) ниже порога"))
    }

    @Test
    fun widgetHealthLabelMarksTheValueAsAnEstimate() {
        assertTrue(english.getValue("widget_health_label").text.contains("~"))
        assertTrue(russian.getValue("widget_health_label").text.contains("~"))
    }

    @Test
    fun capacityFromChargingSessionsIsLabelledAsAnEstimateNotAMeasurement() {
        // The Health card shows Estimates.capacityMah, which is derived from qualifying sessions.
        assertTrue(english.getValue("metric_capacity_estimate").text.contains("Estimated"))
        assertTrue(russian.getValue("metric_capacity_estimate").text.contains("Оценка"))
        assertTrue(english.getValue("metric_capacity_hint").text.contains("charging sessions"))
        assertTrue(russian.getValue("metric_capacity_hint").text.contains("зарядкам"))
        for ((locale, strings) in listOf("en" to english, "ru" to russian)) {
            assertTrue("$locale still has the old measured label", "metric_measured" !in strings)
        }
    }
}
