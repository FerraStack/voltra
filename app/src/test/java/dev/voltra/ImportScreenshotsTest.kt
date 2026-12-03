package dev.voltra

import android.app.Application
import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.background
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.voltra.ui.ImportDialogs
import dev.voltra.ui.VoltraUiState
import dev.voltra.ui.screens.SettingsScreen
import dev.voltra.ui.theme.VoltraTheme
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Locale
import java.util.TimeZone

/**
 * Renders the history-and-data section (idle and while a picked file is being read), the import preview and the
 * Replace confirmation to PNG files, so a reviewer can look at them. It runs only when CI passes
 * `-Pvoltra.screenshotDir=<dir>` (see app/build.gradle.kts); an ordinary test run skips it and writes nothing.
 *
 * Each case is one (language, theme, font scale) on a phone-sized screen (411 x 891 dp). The text and the dates come
 * from the app's own resources and formatters; nothing is stubbed except the numbers in the preview.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class ImportScreenshotsTest(
    private val language: String,
    private val dark: Boolean,
    private val fontScale: Float,
) {
    @get:Rule
    val composeRule = createComposeRule()

    private enum class Screen { SETTINGS, READING, PREVIEW, LEGACY, REPLACE }

    private val day = HistoryStore.DAY_MS
    private val now = 1_796_000_000_000L
    private var previousLocale: Locale? = null
    private var previousZone: TimeZone? = null
    private lateinit var directory: File

    private fun obs(time: Long, level: Int) = Observation(
        time = time,
        level = level,
        plugged = false,
        charging = false,
        counter = null,
        temperature = null,
        screenOn = true,
        plugType = 0,
        currentMicroamps = null,
        voltageMv = 3900,
    )

    /**
     * A 90-day backup of 1,000 samples taken over 100 days (so some are outside the window), three of them dated in
     * the future, and 600 samples already on the device of which 150 are also in the file: every line of the
     * summary has a non-zero number.
     */
    private fun preview(legacy: Boolean): ImportPreview {
        val step = 100 * day / 1_000
        val file = (0 until 1_000).map { obs(now - 100 * day + it * step, 20 + it % 80) } +
            (1..3).map { obs(now + it * day, 50) }
        val local = (0 until 450).map { obs(now - 25 * day + it * 5 * 60_000L, 30 + it % 60) } + file.subList(800, 950)
        val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, "1.0.0", now, 90, file)
            .let { if (legacy) it.copy(formatVersion = 0, retentionDays = null) else it }
        return HistoryBackup.preview(contents, local, currentRetentionDays = 30, now = now)
    }

    @Before
    fun setUp() {
        val target = System.getProperty("voltra.screenshotDir")
        assumeTrue("screenshots are only rendered when CI sets voltra.screenshotDir", target != null)
        directory = File(requireNotNull(target)).also { it.mkdirs() }
        previousLocale = Locale.getDefault()
        previousZone = TimeZone.getDefault()
        Locale.setDefault(Locale.forLanguageTag(language))
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After
    fun tearDown() {
        previousLocale?.let { Locale.setDefault(it) }
        previousZone?.let { TimeZone.setDefault(it) }
    }

    @Test
    fun capturesTheHistoryAndImportScreens() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        val full = preview(legacy = false)
        val legacy = preview(legacy = true)
        var screen by mutableStateOf(Screen.SETTINGS)

        composeRule.setContent {
            val base = LocalContext.current
            val configuration = remember {
                Configuration(application.resources.configuration).apply {
                    setLocale(Locale.forLanguageTag(language))
                    fontScale = this@ImportScreenshotsTest.fontScale
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                        if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                }
            }
            val localized = remember { base.createConfigurationContext(configuration) }
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalContext provides localized,
                LocalConfiguration provides configuration,
                LocalDensity provides Density(density.density, fontScale),
            ) {
                VoltraTheme(darkTheme = dark) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                        SettingsScreen(
                            state = VoltraUiState(importReading = screen == Screen.READING),
                            retentionDays = 30,
                            onDesignInputChanged = {},
                            onSaveDesign = {},
                            onSelectMultiplier = {},
                            onToggleMonitoring = {},
                            onToggleBackground = {},
                            onToggleChargeAlert = {},
                            onPreviewChargeThreshold = {},
                            onCommitChargeThreshold = {},
                            onToggleTempAlert = {},
                            onPreviewTempThreshold = {},
                            onCommitTempThreshold = {},
                            onToggleLowAlert = {},
                            onPreviewLowThreshold = {},
                            onCommitLowThreshold = {},
                            onOpenNotificationSettings = {},
                            onSelectTheme = {},
                            onSelectTemperatureUnit = {},
                            onSelectRetention = {},
                            onExportCsv = {},
                            onExportBackup = {},
                            onExportSessionsCsv = {},
                            onImportBackup = {},
                            onCancelImportRead = {},
                            onRequestClearHistory = {},
                        )
                        when (screen) {
                            Screen.PREVIEW, Screen.LEGACY, Screen.REPLACE -> ImportDialogs(
                                preview = if (screen == Screen.LEGACY) legacy else full,
                                confirmReplace = screen == Screen.REPLACE,
                                onDismissImport = {},
                                onDismissReplace = {},
                                onRequestReplace = {},
                                onConfirm = {},
                            )
                            else -> Unit
                        }
                    }
                }
            }
        }

        val suffix = "$language-${if (dark) "dark" else "light"}-font${(fontScale * 100).toInt()}"
        fun capture(name: String, next: Screen) {
            screen = next
            composeRule.waitForIdle()
            captureScreenRoboImage(File(directory, "$name-$suffix.png").path)
        }

        val clearHistory = localizedString(R.string.action_clear_history)
        screen = Screen.SETTINGS
        composeRule.waitForIdle()
        // The History & Data section is near the bottom of Settings: scroll to its last control.
        composeRule.onNodeWithText(clearHistory).performScrollTo()
        capture("1-history-and-data", Screen.SETTINGS)
        capture("2-history-and-data-reading", Screen.READING)
        capture("3-import-preview", Screen.PREVIEW)
        capture("4-import-preview-plain-csv", Screen.LEGACY)
        capture("5-replace-confirmation", Screen.REPLACE)
    }

    private fun localizedString(id: Int): String {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val configuration = Configuration(context.resources.configuration).apply {
            setLocale(Locale.forLanguageTag(language))
        }
        return context.createConfigurationContext(configuration).getString(id)
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-dark={1}-font={2}")
        fun cases(): List<Array<Any>> = listOf("en", "ru").flatMap { language ->
            listOf(false, true).flatMap { dark ->
                listOf(1.0f, 1.3f).map { fontScale -> arrayOf<Any>(language, dark, fontScale) }
            }
        }
    }
}
