package dev.voltra

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.SizeF
import android.widget.RemoteViews
import java.text.DateFormat
import java.util.Date

class BatteryWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        refresh(context) { app -> BatteryRepository.getInstance(app).sample() }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        manager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        refresh(context) { app ->
            val repository = BatteryRepository.getInstance(app)
            val views = viewsFor(app, repository.readBattery(), newOptions) { repository.cachedHealthPercent() }
            manager.updateAppWidget(appWidgetId, views)
        }
    }

    private fun refresh(context: Context, action: (Context) -> Unit) {
        val app = context.applicationContext
        val pending = goAsync()
        BackgroundExecutor.execute(TAG) {
            try {
                runCatching { action(app) }.onFailure { error ->
                    Log.w(TAG, "Widget update failed", error)
                }
            } finally {
                runCatching { pending.finish() }.onFailure { error ->
                    Log.w(TAG, "Widget PendingResult.finish() failed", error)
                }
            }
        }
    }

    companion object {
        private const val TAG = "VoltraWidget"

        /**
         * Joins non-null detail segments for the widget summary line.
         * Temperature and health are omitted when unavailable. Not a wear score.
         */
        fun detail(
            state: String,
            timeLabel: String,
            temperatureLabel: String? = null,
            healthLabel: String? = null,
        ): String = listOfNotNull(state, timeLabel, temperatureLabel, healthLabel).joinToString(" · ")

        /** Builds the widget's views for [reading]. Kept separate from [update] so it can be tested. */
        internal fun buildViews(
            app: Context,
            reading: Reading,
            heightDp: Int,
            healthPercent: () -> Int? = { null },
        ): RemoteViews {
            val views = RemoteViews(app.packageName, R.layout.battery_widget)
            val dash = app.getString(R.string.placeholder_dash)
            val levelText = if (reading.level >= 0) app.getString(R.string.format_percent, reading.level) else dash
            views.setTextViewText(R.id.widget_level, levelText)
            views.setContentDescription(R.id.widget_level, app.getString(R.string.widget_cd_level, levelText))
            val stateRes = when {
                reading.full && reading.plugged -> R.string.state_charged
                reading.charging -> R.string.state_charging
                reading.plugged -> R.string.state_plugged
                else -> R.string.state_discharging
            }
            val state = app.getString(stateRes)
            val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(reading.time))
            // Allocate optional lines only if they fit after the two unweighted headline rows.
            val detailLines = when {
                heightDp >= 110 -> 3
                heightDp >= 90 -> 2
                else -> 1
            }
            val detailText = if (detailLines == 1) {
                detail(state, time)
            } else {
                val tempUnit = AppPreferences.temperatureUnit(app)
                val temperatureLabel = reading.temperature?.let {
                    app.getString(R.string.widget_temp_label, tempUnit.format(app, it))
                }
                val healthLabel = healthPercent()?.let {
                    app.getString(R.string.widget_health_label, it)
                }
                detail(state, time, temperatureLabel, healthLabel)
            }
            views.setInt(R.id.widget_detail, "setMaxLines", detailLines)
            views.setTextViewText(R.id.widget_detail, detailText)
            val open = PendingIntent.getActivity(
                app,
                1,
                Intent(app, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_root, open)
            views.setOnClickPendingIntent(R.id.widget_level, open)
            views.setOnClickPendingIntent(R.id.widget_detail, open)
            return views
        }

        private fun widgetHeight(options: Bundle): Int =
            options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 72)

        /**
         * Every size the host may show this instance at: on Android 12 and later the host reports
         * one per launcher configuration (for example portrait and landscape), otherwise nothing.
         */
        @Suppress("DEPRECATION")
        internal fun hostSizes(options: Bundle): List<SizeF> {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return emptyList()
            return options.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
                .orEmpty()
                .filter { it.width > 0f && it.height > 0f }
                .distinctBy { it.width to it.height }
        }

        /**
         * One view per size the host reported, so a larger launcher configuration keeps the detail it
         * has room for even when a compact one exists for the same instance. Null when the host
         * reported no sizes (before Android 12, or an old launcher).
         */
        internal fun viewsBySize(
            app: Context,
            reading: Reading,
            options: Bundle,
            healthPercent: () -> Int?,
        ): Map<SizeF, RemoteViews>? = hostSizes(options).takeIf { it.isNotEmpty() }?.associateWith {
            buildViews(app, reading, it.height.toInt(), healthPercent)
        }

        /**
         * The views to send for one widget instance. Responsive where the host supports it; the
         * fallback is the smallest height the host guarantees, which fits in every configuration.
         */
        internal fun viewsFor(
            app: Context,
            reading: Reading,
            options: Bundle,
            healthPercent: () -> Int?,
        ): RemoteViews {
            val sized = viewsBySize(app, reading, options, healthPercent)
            return if (sized != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                RemoteViews(sized)
            } else {
                buildViews(app, reading, widgetHeight(options), healthPercent)
            }
        }

        fun update(context: Context, reading: Reading, healthPercent: () -> Int? = { null }) {
            runCatching {
                val app = context.applicationContext
                val manager = AppWidgetManager.getInstance(app)
                val ids = manager.getAppWidgetIds(ComponentName(app, BatteryWidget::class.java))
                if (ids.isEmpty()) return
                val health by lazy(healthPercent)
                for (id in ids) {
                    manager.updateAppWidget(id, viewsFor(app, reading, manager.getAppWidgetOptions(id)) { health })
                }
            }.onFailure { error ->
                Log.w(TAG, "Failed to update widget views", error)
            }
        }
    }
}
