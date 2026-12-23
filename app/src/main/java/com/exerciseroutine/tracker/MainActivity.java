package com.exerciseroutine.tracker;

import android.Manifest;
import android.app.Activity;
import android.content.ContentProviderOperation;
import android.content.ContentResolver;
import android.content.pm.PackageManager;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.OpenableColumns;
import android.view.WindowManager;
import android.database.Cursor;
import android.provider.CalendarContract;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.TimeZone;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.webkit.WebViewAssetLoader;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Exercise Routine Tracker: the app's pages run inside a WebView, served from the APK's own assets.
 * Logs are kept in a file in the app's private storage (data.json), which Android's own
 * backup also covers. A "Save backup" in the app writes a copy wherever you choose.
 */
public class MainActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final int REQ_PICK_FILE = 1;
    private static final int REQ_SAVE_FILE = 2;
    private static final int REQ_CALENDAR = 3;
    private static final int REQ_AUTO_BACKUP = 4;
    static final String PREFS = "ert";
    private static final String MARKER = "#exercise-routine-tracker";

    private WebView web;
    private View splash;
    private ValueCallback<Uri[]> fileCallback;
    private String pendingBackup;
    private final Handler timerHandler = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock timerLock;
    private final Runnable timerDone = () -> {
        buzz();
        releaseTimerLock();
    };

    private void buzz() {
        try {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            long[] pattern = {0, 350, 150, 350, 150, 350};
            AudioAttributes aa = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build();
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(pattern, -1), aa);
            else v.vibrate(pattern, -1, aa);
        } catch (Exception ignored) {
        }
    }

    private void releaseTimerLock() {
        try {
            if (timerLock != null && timerLock.isHeld()) timerLock.release();
        } catch (Exception ignored) {
        }
        timerLock = null;
    }

    private void js(String code) {
        runOnUiThread(() -> web.evaluateJavascript(code, null));
    }

    private static String jsString(String v) {
        return org.json.JSONObject.quote(v == null ? "" : v);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        web = findViewById(R.id.web);
        splash = findViewById(R.id.splash);
        web.setBackgroundColor(getColor(R.color.bg));
        // Safety net: never leave the splash up for more than 10 seconds.
        splash.postDelayed(this::hideSplash, 10000);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // The app normally says it's ready itself; this is a backstop if it can't.
                splash.postDelayed(MainActivity.this::hideSplash, 3000);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if (HOST.equals(url.getHost())) return false;
                // Demo videos and any other links open in the phone's browser or YouTube app.
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, url));
                } catch (Exception ignored) {
                }
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                pick.setType("*/*");
                try {
                    startActivityForResult(Intent.createChooser(pick, "Choose a backup file"), REQ_PICK_FILE);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        web.addJavascriptInterface(new Bridge(), "AndroidBridge");
        web.loadUrl("https://" + HOST + "/assets/index.html");
    }

    private void jsCall(String fn, String arg) {
        web.evaluateJavascript("window." + fn + " && window." + fn + "(" + arg + ")", null);
    }

    /** Remove the sessions this app added to a calendar (they carry a marker line). */
    private int removeOurs(long cal) {
        ContentResolver cr = getContentResolver();
        return cr.delete(CalendarContract.Events.CONTENT_URI,
                CalendarContract.Events.CALENDAR_ID + "=? AND " + CalendarContract.Events.DESCRIPTION + " LIKE ?",
                new String[]{String.valueOf(cal), "%" + MARKER + "%"});
    }

    /** Remove the original sessions Claude put in your calendar before the app could do it (titles like "Strength A (Phase 1)"). */
    private int removeLegacy() {
        ContentResolver cr = getContentResolver();
        ArrayList<String> args = new ArrayList<>();
        StringBuilder in = new StringBuilder();
        for (String t : new String[]{"Strength A", "Strength B", "Easy run", "Long run"})
            for (int p = 1; p <= 4; p++) { if (in.length() > 0) in.append(','); in.append('?'); args.add(t + " (Phase " + p + ")"); }
        args.add("%Log it in the%");
        return cr.delete(CalendarContract.Events.CONTENT_URI,
                CalendarContract.Events.TITLE + " IN (" + in + ") AND " + CalendarContract.Events.DESCRIPTION + " LIKE ?",
                args.toArray(new String[0]));
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQ_CALENDAR) return;
        boolean ok = results.length > 0;
        for (int r : results) ok &= r == PackageManager.PERMISSION_GRANTED;
        jsCall("__calPerm", String.valueOf(ok));
    }

    private void hideSplash() {
        if (splash == null || splash.getVisibility() == View.GONE) return;
        splash.animate().alpha(0f).setDuration(250).withEndAction(() -> splash.setVisibility(View.GONE)).start();
    }

    private File dataFile() {
        return new File(getFilesDir(), "data.json");
    }

    private class Bridge {
        // ---- calendar ----
        @JavascriptInterface
        public boolean hasCalendarPermission() {
            return checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED;
        }

        @JavascriptInterface
        public void requestCalendarPermission() {
            runOnUiThread(() -> {
                if (hasCalendarPermission()) jsCall("__calPerm", "true");
                else requestPermissions(new String[]{Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR}, REQ_CALENDAR);
            });
        }

        @JavascriptInterface
        public String calendars() {
            JSONArray out = new JSONArray();
            if (!hasCalendarPermission()) return out.toString();
            String[] cols = {CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                    CalendarContract.Calendars.ACCOUNT_NAME, CalendarContract.Calendars.ACCOUNT_TYPE,
                    CalendarContract.Calendars.OWNER_ACCOUNT, CalendarContract.Calendars.IS_PRIMARY};
            String sel = CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL + ">=? AND " + CalendarContract.Calendars.VISIBLE + "=1";
            try (Cursor c = getContentResolver().query(CalendarContract.Calendars.CONTENT_URI, cols, sel,
                    new String[]{String.valueOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR)}, null)) {
                while (c != null && c.moveToNext()) {
                    JSONObject o = new JSONObject();
                    String acct = c.getString(2), owner = c.getString(4);
                    o.put("id", c.getLong(0));
                    o.put("name", c.getString(1));
                    o.put("account", acct);
                    o.put("google", "com.google".equals(c.getString(3)));
                    o.put("primary", c.getInt(5) == 1 || (acct != null && acct.equals(owner) && acct.equals(c.getString(1))));
                    out.put(o);
                }
            } catch (Exception ignored) {
            }
            return out.toString();
        }

        @JavascriptInterface
        public void clearCalendar(String calId) {
            new Thread(() -> {
                try { removeOurs(Long.parseLong(calId)); } catch (Exception ignored) { }
            }).start();
        }

        @JavascriptInterface
        public void syncCalendar(String calId, String eventsJson) {
            new Thread(() -> {
                JSONObject res = new JSONObject();
                try {
                    long cal = Long.parseLong(calId);
                    int removed = removeOurs(cal) + removeLegacy();
                    JSONArray evs = new JSONArray(eventsJson);
                    String tz = TimeZone.getDefault().getID();
                    ArrayList<ContentProviderOperation> ops = new ArrayList<>();
                    int added = 0;
                    for (int i = 0; i < evs.length(); i++) {
                        JSONObject e = evs.getJSONObject(i);
                        int back = ops.size();
                        ops.add(ContentProviderOperation.newInsert(CalendarContract.Events.CONTENT_URI)
                                .withValue(CalendarContract.Events.CALENDAR_ID, cal)
                                .withValue(CalendarContract.Events.TITLE, e.getString("title"))
                                .withValue(CalendarContract.Events.DESCRIPTION, e.getString("desc"))
                                .withValue(CalendarContract.Events.DTSTART, e.getLong("start"))
                                .withValue(CalendarContract.Events.DTEND, e.getLong("end"))
                                .withValue(CalendarContract.Events.EVENT_TIMEZONE, tz)
                                .withValue(CalendarContract.Events.HAS_ALARM, 1)
                                .build());
                        ops.add(ContentProviderOperation.newInsert(CalendarContract.Reminders.CONTENT_URI)
                                .withValueBackReference(CalendarContract.Reminders.EVENT_ID, back)
                                .withValue(CalendarContract.Reminders.MINUTES, 30)
                                .withValue(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
                                .build());
                        added++;
                        if (ops.size() >= 100) { getContentResolver().applyBatch(CalendarContract.AUTHORITY, ops); ops.clear(); }
                    }
                    if (!ops.isEmpty()) getContentResolver().applyBatch(CalendarContract.AUTHORITY, ops);
                    res.put("ok", true).put("added", added).put("removed", removed);
                } catch (Exception ex) {
                    try { res.put("ok", false).put("error", ex.getClass().getSimpleName()); } catch (Exception ignored) { }
                }
                runOnUiThread(() -> jsCall("__calResult", res.toString()));
            }).start();
        }

        @JavascriptInterface
        public void vibrate() {
            buzz();
        }

        // Rest timer: keeps the phone awake just long enough to buzz when the rest ends, even with the screen off.
        @JavascriptInterface
        public void startTimer(long ms) {
            runOnUiThread(() -> {
                timerHandler.removeCallbacks(timerDone);
                releaseTimerLock();
                try {
                    PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                    timerLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ert:rest");
                    timerLock.acquire(ms + 10000);
                } catch (Exception ignored) {
                }
                timerHandler.postDelayed(timerDone, Math.max(0, ms));
            });
        }

        @JavascriptInterface
        public void cancelTimer() {
            runOnUiThread(() -> {
                timerHandler.removeCallbacks(timerDone);
                releaseTimerLock();
            });
        }

        @JavascriptInterface
        public void keepAwake(boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        @JavascriptInterface
        public void setWidget(String json) {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("widget", json).apply();
            NextUpWidget.updateAll(MainActivity.this);
        }

        @JavascriptInterface
        public void pickAutoBackup() {
            runOnUiThread(() -> {
                Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                create.addCategory(Intent.CATEGORY_OPENABLE);
                create.setType("application/json");
                create.putExtra(Intent.EXTRA_TITLE, "routine-backup.json");
                create.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try {
                    startActivityForResult(create, REQ_AUTO_BACKUP);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Couldn't open the file picker", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void writeAutoBackup(String json) {
            String u = getSharedPreferences(PREFS, MODE_PRIVATE).getString("autoBackupUri", null);
            if (u == null) {
                js("window.__autoBackupResult && window.__autoBackupResult(false)");
                return;
            }
            new Thread(() -> {
                boolean ok = false;
                try (OutputStream out = getContentResolver().openOutputStream(Uri.parse(u), "wt")) {
                    if (out != null) {
                        out.write(json.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        ok = true;
                    }
                } catch (Exception ignored) {
                }
                js("window.__autoBackupResult && window.__autoBackupResult(" + ok + ")");
            }).start();
        }

        @JavascriptInterface
        public void ready() {
            runOnUiThread(MainActivity.this::hideSplash);
        }

        @JavascriptInterface
        public String load() {
            File f = dataFile();
            if (!f.exists()) return "";
            try (InputStream in = new FileInputStream(f)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return out.toString("UTF-8");
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void save(String json) {
            // Write to a temporary file first, then swap it in, so a crash mid-save can't corrupt your logs.
            File tmp = new File(getFilesDir(), "data.json.tmp");
            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write(json.getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (Exception e) {
                return;
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(dataFile());
        }

        @JavascriptInterface
        public void saveBackup(String json, String fileName) {
            pendingBackup = json;
            runOnUiThread(() -> {
                Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                create.addCategory(Intent.CATEGORY_OPENABLE);
                create.setType("application/json");
                create.putExtra(Intent.EXTRA_TITLE, fileName);
                try {
                    startActivityForResult(create, REQ_SAVE_FILE);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Couldn't open the save screen", Toast.LENGTH_SHORT).show();
                }
            });
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        Uri uri = (resultCode == RESULT_OK && data != null) ? data.getData() : null;
        if (requestCode == REQ_PICK_FILE) {
            if (fileCallback != null) {
                fileCallback.onReceiveValue(uri != null ? new Uri[]{uri} : null);
                fileCallback = null;
            }
        } else if (requestCode == REQ_AUTO_BACKUP) {
            boolean ok = false;
            String name = "";
            if (uri != null) {
                try {
                    getContentResolver().takePersistableUriPermission(uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Exception ignored) {
                }
                try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                    if (c != null && c.moveToFirst()) name = c.getString(0);
                } catch (Exception ignored) {
                }
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("autoBackupUri", uri.toString()).apply();
                ok = true;
            }
            web.evaluateJavascript("window.__autoBackupPicked && window.__autoBackupPicked(" + ok + "," + jsString(name) + ")", null);
        } else if (requestCode == REQ_SAVE_FILE) {
            boolean ok = false;
            if (uri != null && pendingBackup != null) {
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out != null) {
                        out.write(pendingBackup.getBytes(StandardCharsets.UTF_8));
                        ok = true;
                    }
                } catch (Exception ignored) {
                }
            }
            pendingBackup = null;
            web.evaluateJavascript("window.__backupResult && window.__backupResult(" + ok + ")", null);
            if (ok) Toast.makeText(this, "Backup saved", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onDestroy() {
        timerHandler.removeCallbacks(timerDone);
        releaseTimerLock();
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        // Let the app go back a screen first; close only from the main screen.
        web.evaluateJavascript("window.__appBack ? window.__appBack() : false", value -> {
            if (!"true".equals(value)) finish();
        });
    }
}
