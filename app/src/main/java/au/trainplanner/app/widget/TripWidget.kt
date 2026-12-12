package au.trainplanner.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import au.trainplanner.app.BuildConfig
import au.trainplanner.app.MainActivity
import au.trainplanner.app.R
import au.trainplanner.app.TrainPlannerApp
import au.trainplanner.app.data.SettingsStore
import au.trainplanner.app.data.realtime.RealtimeClient
import au.trainplanner.routing.Favourites
import au.trainplanner.routing.LiveFeed
import au.trainplanner.routing.LiveLevel
import au.trainplanner.routing.Planner
import au.trainplanner.routing.live
import au.trainplanner.routing.toClock
import au.trainplanner.routing.tuned
import au.trainplanner.routing.withLive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.TimeUnit

/**
 * Home-screen widget: the next trains for a trip on the Saved tab (chosen in Settings, the
 * first by default), with the Settings' planning choices and live delays
 * when an API key is set. ⇄ flips it to the way back, ↻ refreshes, a tap opens the app.
 * Android refreshes it every 30 minutes at most, so the times say when they were worked out.
 */
class TripWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = refresh(context, ids)

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_REFRESH -> refresh(context, ids(context))
            ACTION_FLIP -> {
                val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                p.edit().putBoolean(REVERSE, !p.getBoolean(REVERSE, false)).apply()
                refresh(context, ids(context))
            }
            else -> super.onReceive(context, intent)
        }
    }

    private fun refresh(context: Context, ids: IntArray) {
        if (ids.isEmpty()) return
        val manager = AppWidgetManager.getInstance(context)
        // Show that it's working straight away; the trip itself can take a few seconds.
        for (id in ids) manager.partiallyUpdateAppWidget(id, RemoteViews(context.packageName, R.layout.widget_trip).apply {
            setTextViewText(R.id.widget_footer, "Updating…")
        })
        val pending = goAsync()
        scope.launch {
            try {
                val views = build(context)
                for (id in ids) manager.updateAppWidget(id, views)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val ACTION_REFRESH = "au.trainplanner.app.widget.REFRESH"
        private const val ACTION_FLIP = "au.trainplanner.app.widget.FLIP"
        private const val PREFS = "planner"
        private const val FAVOURITES = "favourites"
        private const val LIVE_KEY = "live_key"
        private const val REVERSE = "widget_reverse"
        private const val ROWS = 3
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        private fun ids(context: Context): IntArray =
            AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, TripWidget::class.java))

        /** Redraws every widget, for when the saved trips or the timetable change. */
        fun refreshAll(context: Context) {
            if (ids(context).isEmpty()) return
            context.sendBroadcast(Intent(context, TripWidget::class.java).setAction(ACTION_REFRESH))
        }

        private fun broadcast(context: Context, action: String, code: Int): PendingIntent =
            PendingIntent.getBroadcast(
                context, code, Intent(context, TripWidget::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        private suspend fun build(context: Context): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_trip)
            val open = PendingIntent.getActivity(
                context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_root, open)
            views.setOnClickPendingIntent(R.id.widget_refresh, broadcast(context, ACTION_REFRESH, 1))
            views.setOnClickPendingIntent(R.id.widget_flip, broadcast(context, ACTION_FLIP, 2))
            val rows = listOf(R.id.widget_row1, R.id.widget_row2, R.id.widget_row3)
            fun message(title: String, text: String): RemoteViews {
                views.setTextViewText(R.id.widget_title, title)
                views.setTextViewText(R.id.widget_row1, text)
                views.setViewVisibility(R.id.widget_row1, View.VISIBLE)
                for (r in rows.drop(1)) views.setViewVisibility(r, View.GONE)
                views.setTextViewText(R.id.widget_footer, "")
                views.setViewVisibility(R.id.widget_flip, View.GONE)
                return views
            }

            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val favs = Favourites.decode(prefs.getString(FAVOURITES, "") ?: "")
            val fav = (favs.getOrNull(SettingsStore.widgetTrip(prefs)) ?: favs.firstOrNull())
                ?: return message("Train Planner", "Save a trip on the app's Saved tab to see its next trains here.")
            val reverse = prefs.getBoolean(REVERSE, false)
            val (fromName, toName) = if (reverse) fav.to to fav.from else fav.from to fav.to
            views.setViewVisibility(R.id.widget_flip, View.VISIBLE)
            val title = "$fromName → $toName"

            val app = context.applicationContext as TrainPlannerApp
            app.repository.feedInfo() ?: return message(title, "Open Train Planner and download the timetable first.").also {
                views.setViewVisibility(R.id.widget_flip, View.VISIBLE)
            }
            val today = LocalDate.now()
            val tt = try {
                app.repository.timetableFor(today).timetable
            } catch (e: Exception) {
                return message(title, "Couldn't load today's timetable. Open the app to check it.").also {
                    views.setViewVisibility(R.id.widget_flip, View.VISIBLE)
                }
            }
            val from = tt.stationByName(fromName)
            val to = tt.stationByName(toName)
            if (from == null || to == null) {
                return message(title, "Couldn't find ${if (from == null) fromName else toName} in today's timetable.").also {
                    views.setViewVisibility(R.id.widget_flip, View.VISIBLE)
                }
            }

            val key = prefs.getString(LIVE_KEY, null)?.takeIf { it.isNotBlank() } ?: BuildConfig.TRANSPORT_VIC_API_KEY
            val feed: LiveFeed? = if (key.isBlank()) null else try {
                RealtimeClient(OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS).build()).fetch(key)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            val settings = SettingsStore.load(prefs)
            val base = feed?.let { tt.withLive(it) } ?: tt
            val timesLive = base !== tt
            val ptt = base.tuned(settings)
            val now = LocalTime.now().toSecondOfDay()
            val options = Planner(ptt).compare(from.index, to.index, now, maxExtraMinutes = settings.cutoffMinutes)
                .mapNotNull { it.journey?.let { j -> it to j } }
                .sortedBy { it.second.departure }
                .take(ROWS)

            views.setTextViewText(R.id.widget_title, title)
            if (options.isEmpty()) {
                message(title, "No more trains today in the timetable.")
                views.setViewVisibility(R.id.widget_flip, View.VISIBLE)
            }
            for ((i, r) in rows.withIndex()) {
                val o = options.getOrNull(i)
                if (o == null) {
                    if (options.isNotEmpty()) views.setViewVisibility(r, View.GONE)
                    continue
                }
                val (option, j) = o
                val mins = (j.departure - now) / 60
                val leaves = when {
                    mins <= 0 -> "leaves now"
                    mins < 60 -> "in $mins min"
                    else -> "in ${mins / 60} h ${mins % 60} min"
                }
                val live = feed?.let { j.live(ptt, it, timesAreLive = timesLive) }
                val news = when {
                    live == null || live.level == LiveLevel.NONE -> ""
                    live.cancelled -> " · cancelled"
                    live.level == LiveLevel.ON_TIME -> " · on time"
                    else -> " · " + live.summary.substringBefore(". ")
                }
                views.setTextViewText(
                    r,
                    "${j.departure.toClock()} → ${j.arrival.toClock()}  $leaves$news\n${option.label}",
                )
                views.setViewVisibility(r, View.VISIBLE)
            }
            val liveText = when {
                key.isBlank() -> ""
                feed == null -> ", live info didn't load"
                timesLive -> ", with live times"
                else -> ", live"
            }
            views.setTextViewText(R.id.widget_footer, "Worked out at ${now.toClock()}$liveText")
            return views
        }
    }
}
