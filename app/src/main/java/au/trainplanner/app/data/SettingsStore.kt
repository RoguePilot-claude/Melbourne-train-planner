package au.trainplanner.app.data

import android.content.SharedPreferences
import au.trainplanner.routing.PlanSettings

/** The Settings tab's choices, kept in the app's "planner" preferences for the app and widget. */
object SettingsStore {
    private const val CUTOFF = "cutoff_minutes"
    private const val EXTRA_CHANGE = "extra_change_minutes"
    private const val WALK = "walk_percent"
    private const val LIVE_AUTO = "live_auto"
    private const val WIDGET_TRIP = "widget_trip"

    fun load(prefs: SharedPreferences): PlanSettings = PlanSettings(
        cutoffMinutes = prefs.getInt(CUTOFF, PlanSettings().cutoffMinutes),
        extraChangeMinutes = prefs.getInt(EXTRA_CHANGE, 0),
        walkPercent = prefs.getInt(WALK, 100),
        liveAuto = prefs.getBoolean(LIVE_AUTO, true),
    ).checked()

    fun save(prefs: SharedPreferences, s: PlanSettings) {
        prefs.edit()
            .putInt(CUTOFF, s.cutoffMinutes)
            .putInt(EXTRA_CHANGE, s.extraChangeMinutes)
            .putInt(WALK, s.walkPercent)
            .putBoolean(LIVE_AUTO, s.liveAuto)
            .apply()
    }

    /** Which saved trip the home-screen widget shows (0 = the first). */
    fun widgetTrip(prefs: SharedPreferences): Int = prefs.getInt(WIDGET_TRIP, 0).coerceAtLeast(0)

    fun setWidgetTrip(prefs: SharedPreferences, index: Int) {
        prefs.edit().putInt(WIDGET_TRIP, index.coerceAtLeast(0)).apply()
    }
}
