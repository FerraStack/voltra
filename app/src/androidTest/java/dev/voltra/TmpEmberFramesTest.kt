package dev.voltra

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import java.util.TimeZone

/** Temporary capture of review frames; removed again before the change is merged. */
@RunWith(AndroidJUnit4::class)
class TmpEmberFramesTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val target: Context = instrumentation.targetContext
    private val automation = instrumentation.uiAutomation

    @Test
    fun captureFrames() {
        val theme = requireNotNull(InstrumentationRegistry.getArguments().getString("theme"))
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        Locale.setDefault(Locale.US)
        val out = File(target.filesDir, "frames/$theme").apply { mkdirs() }
        icons(out)
        widgets(out, theme == "dark")
        notifications(out)
    }

    private fun reading(level: Int, plugged: Boolean, temperature: Float) = Reading(
        level = level,
        charging = plugged,
        full = false,
        plugged = plugged,
        screenOn = true,
        temperature = temperature,
        voltage = 4000,
        current = null,
        averageCurrent = null,
        energyNwh = null,
        counter = null,
        status = BatteryHealthStatus.GOOD,
        source = if (plugged) PowerSource.AC else PowerSource.BATTERY,
        chargeMinutes = null,
        cycles = null,
        time = 1_700_000_000_000L,
    )

    /** The three small icons at 24 and 16 dp, at 2.625x and 1x, on a dark and a light bar. */
    private fun icons(out: File) {
        val sizes = listOf(63, 42, 24, 16)
        val drawables = listOf(R.drawable.ic_stat_voltra, R.drawable.ic_stat_low_battery, R.drawable.ic_stat_temp)
        val cell = 84
        val bitmap = Bitmap.createBitmap(cell * sizes.size * drawables.size, cell * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        listOf(0xFF000000.toInt() to 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt() to 0xFF1F1F1F.toInt())
            .forEachIndexed { row, (bar, tint) ->
                paint.color = bar
                canvas.drawRect(0f, (row * cell).toFloat(), bitmap.width.toFloat(), ((row + 1) * cell).toFloat(), paint)
                var column = 0
                for (id in drawables) {
                    for (size in sizes) {
                        val icon = requireNotNull(target.getDrawable(id)).mutate()
                        icon.setTint(tint)
                        val left = column * cell + (cell - size) / 2
                        val top = row * cell + (cell - size) / 2
                        icon.setBounds(left, top, left + size, top + size)
                        icon.draw(canvas)
                        column++
                    }
                }
            }
        save(out, "icons", bitmap)
    }

    /** Live widget at 180x110 and 110x72 dp and the picker preview, English and Russian. */
    private fun widgets(out: File, dark: Boolean) = instrumentation.runOnMainSync {
        val density = target.resources.displayMetrics.density
        fun px(dp: Int) = (dp * density).toInt()
        val bitmap = Bitmap.createBitmap(px(180 + 110 + 180 + 48), px(2 * 110 + 36), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(if (dark) 0xff101713.toInt() else 0xfff4f7f3.toInt())
        listOf("en", "ru").forEachIndexed { row, language ->
            val config = Configuration(target.resources.configuration).apply {
                setLocale(Locale.forLanguageTag(language))
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            }
            val themed = target.createConfigurationContext(config)
            val host = FrameLayout(themed)
            val views = listOf(
                Triple(BatteryWidget.buildViews(themed, reading(84, false, 31.4f), 110) { 94 }.apply(themed, host), 180, 110),
                Triple(BatteryWidget.buildViews(themed, reading(84, false, 31.4f), 72) { 94 }.apply(themed, host), 110, 72),
                Triple(LayoutInflater.from(themed).inflate(R.layout.battery_widget_preview, host, false), 180, 110),
            )
            var left = px(12)
            for ((view, width, height) in views) {
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(px(width), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(px(height), View.MeasureSpec.EXACTLY),
                )
                view.layout(0, 0, px(width), px(height))
                canvas.save()
                canvas.translate(left.toFloat(), px(12 + row * 122).toFloat())
                view.draw(canvas)
                canvas.restore()
                left += px(width + 12)
            }
        }
        save(out, "widget", bitmap)
    }

    /** The real notifications, seen in the status bar over the app and expanded in the shade. */
    private fun notifications(out: File) {
        val activity = instrumentation.startActivitySync(
            Intent(target, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        try {
            ChargeAlert.setThreshold(target, 80)
            ChargeAlert.setEnabled(target, true)
            MonitorService.start(target)
            ChargeAlert.onReading(target, reading(84, true, 31.4f))
            SystemClock.sleep(5_000)
            screenshot(out, "statusbar-voltra")
            shade(out, "shade-voltra")
            // The app group's expand chevron on the 1080x2400 emulator this capture runs on.
            shell("cmd statusbar expand-notifications")
            SystemClock.sleep(3_000)
            shell("input tap 945 642")
            SystemClock.sleep(3_000)
            screenshot(out, "expanded-voltra")
            shell("cmd statusbar collapse")
            SystemClock.sleep(2_000)

            LowBatteryAlert.setThreshold(target, 20)
            LowBatteryAlert.setEnabled(target, true)
            assertTrue(LowBatteryAlert.onReading(target, reading(15, false, 31.4f)))
            TemperatureAlert.setThreshold(target, 40)
            TemperatureAlert.setEnabled(target, true)
            assertTrue(TemperatureAlert.onReading(target, reading(84, true, 43.5f)))
            SystemClock.sleep(3_000)
            screenshot(out, "statusbar-all")
            shade(out, "shade-all")
        } finally {
            MonitorService.stop(target)
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun shade(out: File, name: String) {
        shell("cmd statusbar expand-notifications")
        SystemClock.sleep(3_000)
        screenshot(out, name)
        shell("cmd statusbar collapse")
        SystemClock.sleep(2_000)
    }

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
    }

    private fun screenshot(out: File, name: String) = save(out, name, requireNotNull(automation.takeScreenshot()))

    private fun save(out: File, name: String, bitmap: Bitmap) {
        File(out, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }
}
