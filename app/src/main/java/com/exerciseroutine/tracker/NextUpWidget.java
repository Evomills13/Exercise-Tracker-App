package com.exerciseroutine.tracker;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Locale;

/** Home-screen widget: shows the next planned session. The app sends it the next two weeks of sessions. */
public class NextUpWidget extends AppWidgetProvider {

    static void updateAll(Context ctx) {
        AppWidgetManager m = AppWidgetManager.getInstance(ctx);
        int[] ids = m.getAppWidgetIds(new ComponentName(ctx, NextUpWidget.class));
        if (ids.length > 0) new NextUpWidget().onUpdate(ctx, m, ids);
    }

    @Override
    public void onUpdate(Context ctx, AppWidgetManager m, int[] ids) {
        String label = "Next up", title = "Open the app", when = "", detail = "Your next session shows here.";
        try {
            JSONArray list = new JSONArray(ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE).getString("widget", "[]"));
            long cutoff = System.currentTimeMillis() - 2 * 3600 * 1000L;
            for (int i = 0; i < list.length(); i++) {
                JSONObject o = list.getJSONObject(i);
                long at = o.getLong("at");
                if (at < cutoff) continue;
                title = o.optString("title", "Session");
                detail = o.optString("detail", "");
                when = describe(at);
                label = "Next up · week " + o.optInt("week", 0);
                break;
            }
            if (list.length() > 0 && when.isEmpty()) {
                title = "All caught up";
                detail = "Open the app to see the plan.";
            }
        } catch (Exception ignored) {
        }
        Intent open = new Intent(ctx, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        for (int id : ids) {
            RemoteViews v = new RemoteViews(ctx.getPackageName(), R.layout.widget_next);
            v.setTextViewText(R.id.w_label, label);
            v.setTextViewText(R.id.w_title, title);
            v.setTextViewText(R.id.w_when, when);
            v.setTextViewText(R.id.w_detail, detail);
            v.setOnClickPendingIntent(R.id.w_root, pi);
            m.updateAppWidget(id, v);
        }
    }

    private static String describe(long at) {
        Calendar now = Calendar.getInstance(), c = Calendar.getInstance();
        c.setTimeInMillis(at);
        String time = new SimpleDateFormat("h:mma", Locale.UK).format(c.getTime()).toLowerCase(Locale.UK).replace(":00", "");
        Calendar tmr = (Calendar) now.clone();
        tmr.add(Calendar.DAY_OF_YEAR, 1);
        String day;
        if (same(c, now)) day = "Today";
        else if (same(c, tmr)) day = "Tomorrow";
        else day = new SimpleDateFormat("EEE d MMM", Locale.UK).format(c.getTime());
        return day + " · " + time;
    }

    private static boolean same(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }
}
