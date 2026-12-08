package dev.voltra

import android.app.Application
import android.content.res.Configuration
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ApplicationProvider
import dev.voltra.ui.theme.VoltraDarkColorScheme
import dev.voltra.ui.theme.VoltraLightColorScheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The colours that live twice stay equal: the window background resource, shown before Compose draws, is the
 * background of the theme of the same night mode, and the dark theme uses the widget card's palette.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThemePaletteTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun windowBackground(night: Int): Int {
        val config = Configuration(app.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
        }
        return app.createConfigurationContext(config).getColor(R.color.window_background)
    }

    @Test
    fun windowBackgroundIsTheThemeBackground() {
        assertEquals(VoltraLightColorScheme.background.toArgb(), windowBackground(Configuration.UI_MODE_NIGHT_NO))
        assertEquals(VoltraDarkColorScheme.background.toArgb(), windowBackground(Configuration.UI_MODE_NIGHT_YES))
    }

    @Test
    fun darkThemeUsesTheWidgetPalette() {
        val scheme = VoltraDarkColorScheme
        assertEquals(app.getColor(R.color.widget_surface), scheme.surfaceContainer.toArgb())
        assertEquals(app.getColor(R.color.widget_brand), scheme.primary.toArgb())
        assertEquals(app.getColor(R.color.widget_level_text), scheme.onPrimaryContainer.toArgb())
        assertEquals(app.getColor(R.color.widget_detail_text), scheme.onSurfaceVariant.toArgb())
        assertEquals(app.getColor(R.color.widget_stroke), scheme.outlineVariant.toArgb())
    }
}
