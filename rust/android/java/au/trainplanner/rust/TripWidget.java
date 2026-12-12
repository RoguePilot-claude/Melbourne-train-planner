package au.trainplanner.rust;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.RemoteViews;

/**
 * Home-screen widget for the Rust app: the next trains for a saved trip (chosen in Settings,
 * the first by default), worked out by the app's Rust code with its planning choices and live
 * delays when an API key is set. ⇄ flips it to the way back, ↻ refreshes, a tap opens the app.
 * Android refreshes it every 30 minutes at most, so the footer says when it was worked out.
 */
public class TripWidget extends AppWidgetProvider {
    private static final String ACTION_REFRESH = "au.trainplanner.rust.widget.REFRESH";
    private static final String ACTION_FLIP = "au.trainplanner.rust.widget.FLIP";
    private static final String PREFS = "widget";
    private static final String REVERSE = "reverse";

    private static boolean loaded;
    private static String loadError;

    static synchronized boolean loadRust() {
        if (loaded) return true;
        try {
            System.loadLibrary("c++_shared");
            System.loadLibrary("trainplanner_android");
            loaded = true;
        } catch (Throwable t) {
            loadError = String.valueOf(t);
        }
        return loaded;
    }

    /** Lines from the Rust side: title, footer, "1"/"0" for ⇄, a warning that the timetable is
     *  out of date (or ""), then the rows, split by U+001E. */
    private static native String nativeView(String dataDir, boolean reverse);

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
        refresh(context, ids);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (ACTION_REFRESH.equals(action)) {
            refresh(context, ids(context));
        } else if (ACTION_FLIP.equals(action)) {
            SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            p.edit().putBoolean(REVERSE, !p.getBoolean(REVERSE, false)).apply();
            refresh(context, ids(context));
        } else {
            super.onReceive(context, intent);
        }
    }

    /** Redraws every widget; the app calls this when saved trips, settings or the timetable change. */
    public static void refreshAll(Context context) {
        if (ids(context).length == 0) return;
        context.sendBroadcast(new Intent(context, TripWidget.class).setAction(ACTION_REFRESH));
    }

    private static int[] ids(Context context) {
        return AppWidgetManager.getInstance(context).getAppWidgetIds(new ComponentName(context, TripWidget.class));
    }

    private void refresh(Context context, int[] ids) {
        if (ids.length == 0) return;
        final Context app = context.getApplicationContext();
        final AppWidgetManager manager = AppWidgetManager.getInstance(app);
        // Show that it's working straight away; loading the timetable can take a few seconds.
        RemoteViews busy = new RemoteViews(app.getPackageName(), R.layout.widget_trip);
        busy.setTextViewText(R.id.widget_footer, "Updating…");
        for (int id : ids) manager.partiallyUpdateAppWidget(id, busy);
        final PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                RemoteViews views = build(app);
                for (int id : ids) manager.updateAppWidget(id, views);
            } finally {
                pending.finish();
            }
        }, "trip-widget").start();
    }

    private static PendingIntent broadcast(Context context, String action, int code) {
        return PendingIntent.getBroadcast(context, code, new Intent(context, TripWidget.class).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static RemoteViews build(Context context) {
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_trip);
        Intent open = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        if (open != null) {
            views.setOnClickPendingIntent(R.id.widget_root,
                    PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        }
        views.setOnClickPendingIntent(R.id.widget_refresh, broadcast(context, ACTION_REFRESH, 1));
        views.setOnClickPendingIntent(R.id.widget_flip, broadcast(context, ACTION_FLIP, 2));

        String text = null;
        if (loadRust()) {
            boolean reverse = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(REVERSE, false);
            try {
                text = nativeView(context.getFilesDir().getAbsolutePath(), reverse);
            } catch (Throwable t) {
                loadError = String.valueOf(t);
            }
        }
        if (text == null) {
            text = "Trains (Rust)\u001e\u001e0\u001e\u001eCouldn't work out the trains: " + loadError;
        }
        String[] parts = text.split("\u001e", -1);
        views.setTextViewText(R.id.widget_title, parts.length > 0 ? parts[0] : "Trains (Rust)");
        views.setTextViewText(R.id.widget_footer, parts.length > 1 ? parts[1] : "");
        views.setViewVisibility(R.id.widget_flip, parts.length > 2 && parts[2].equals("1") ? View.VISIBLE : View.GONE);
        String warning = parts.length > 3 ? parts[3] : "";
        views.setTextViewText(R.id.widget_warning, warning);
        views.setViewVisibility(R.id.widget_warning, warning.isEmpty() ? View.GONE : View.VISIBLE);
        int[] rows = {R.id.widget_row1, R.id.widget_row2, R.id.widget_row3};
        for (int i = 0; i < rows.length; i++) {
            int p = 4 + i;
            if (p < parts.length) {
                views.setTextViewText(rows[i], parts[p]);
                views.setViewVisibility(rows[i], View.VISIBLE);
            } else {
                views.setViewVisibility(rows[i], View.GONE);
            }
        }
        return views;
    }
}
