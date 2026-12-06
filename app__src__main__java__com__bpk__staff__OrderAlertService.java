package com.bpk.staff;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.telephony.SmsManager;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashSet;
import java.util.Set;

/** Runs while the cashier is logged in. Checks the server every few seconds, even with the screen off,
 *  and when a new online order arrives it wakes the tablet, opens the app and rings until someone opens it. */
public class OrderAlertService extends Service {
    private static final String CH_ONGOING = "bpk_ongoing";
    private static final String CH_ORDERS = "bpk_orders_v1";
    private static final long EVERY_MS = 4000;
    private volatile boolean running = false;
    private Thread worker;
    private PowerManager.WakeLock cpu;
    private final Set<String> known = new HashSet<>();
    private boolean first = true;
    private Ringtone ring;
    private MediaPlayer mp;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean ringing = false;
    // the alarm follows Admin > Settings > Sounds (sound, on/off, who hears it, length, repeat)
    private volatile boolean planSet = false, planMute = false;
    private volatile File planFile = null;
    private volatile long planPlayMs = 0, planGapMs = 0;
    private JSONObject cfgCache = null;
    private long cfgAt = 0;
    private final Runnable cycleRun = new Runnable() { @Override public void run() { playCycle(); } };
    private final Runnable cutRun = new Runnable() { @Override public void run() { cutPlayer(); } };
    private volatile long testUntil = 0;

    @Override
    public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        makeChannels();
        final boolean test = intent != null && "TEST".equals(intent.getAction());
        final boolean stopTest = intent != null && "STOPTEST".equals(intent.getAction());
        Notification n = new Notification.Builder(this, CH_ONGOING)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("BPK: waiting for orders and calls")
                .setContentText("The tablet will wake up for new orders, kitchen service and customer calls.")
                .setContentIntent(openApp())
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(11, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(11, n);
        if (!running) {
            running = true;
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) { cpu = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bpkstaff:poll"); cpu.acquire(); }
            worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (running) {
                        try { poll(); } catch (Exception ignored) { }
                        try { smsStep(); } catch (Exception ignored) { }   // texts (loyalty codes, receipts...) go out even while the screen is off
                        try { Thread.sleep(EVERY_MS); } catch (InterruptedException e) { break; }
                    }
                }
            });
            worker.start();
        }
        if (stopTest) { testUntil = 0; stopRing(); }
        else if (test) { testUntil = System.currentTimeMillis() + 12000; planSet = false; startRing(); ui.postDelayed(new Runnable() { @Override public void run() { stopRing(); } }, 12000); }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (worker != null) worker.interrupt();
        stopRing();
        if (cpu != null && cpu.isHeld()) cpu.release();
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.cancel(12);
        super.onDestroy();
    }

    private PendingIntent openApp() {
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private void makeChannels() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CH_ONGOING, "Waiting for orders", NotificationManager.IMPORTANCE_LOW));
        NotificationChannel oc = new NotificationChannel(CH_ORDERS, "New online order", NotificationManager.IMPORTANCE_HIGH);
        oc.setSound(null, null);   // the service rings by itself so it can repeat
        oc.enableVibration(true);
        oc.setVibrationPattern(new long[]{0, 500, 250, 500, 250, 500});
        oc.setBypassDnd(true);
        oc.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(oc);
    }

    private void newOrder(String title, String text) {
        // 1) turn the screen on
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                @SuppressWarnings("deprecation")
                PowerManager.WakeLock w = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, "bpkstaff:wake");
                int mins = getSharedPreferences("bpk", MODE_PRIVATE).getInt("awake_min", 2); w.acquire(Math.max(1, mins) * 60000L);   // screen on for the Admin-chosen minutes, then it may sleep again
            }
        } catch (Exception ignored) { }
        // 2) notification that opens the app over the lock screen
        PendingIntent open = openApp();
        Notification n = new Notification.Builder(this, CH_ORDERS)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(title)
                .setContentText(text)
                .setCategory(Notification.CATEGORY_ALARM)
                .setContentIntent(open)
                .setFullScreenIntent(open, true)
                .setAutoCancel(true)
                .setOngoing(false)
                .build();
        ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).notify(12, n);
        // 3) try to open the app straight away (works when the tablet allows "display over other apps")
        try { Intent i = new Intent(this, MainActivity.class); i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP); startActivity(i); } catch (Exception ignored) { }
        startRing();
    }

    private void startRing() {
        if (ringing) return;
        ringing = true;
        if (planSet && planMute) { ringing = false; return; }   // switched off (or not for this tablet) in Admin > Settings > Sounds
        if (planSet && planFile != null) {
            ui.post(new Runnable() { @Override public void run() {
                try { AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE); if (am != null) am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0); } catch (Exception ignored) { }
                playCycle();
            } });
            ui.postDelayed(new Runnable() { @Override public void run() { stopRing(); } }, 120000);
            return;
        }
        ui.post(new Runnable() {
            @Override
            public void run() {
                // our own sound (res/raw/bpk_order), on the ALARM volume, pushed to maximum so it can be heard from far away
                try {
                    AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                    if (am != null) am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
                } catch (Exception ignored) { }
                try {
                    AssetFileDescriptor fd = getResources().openRawResourceFd(R.raw.bpk_order);
                    mp = new MediaPlayer();
                    mp.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
                    mp.setDataSource(fd.getFileDescriptor(), fd.getStartOffset(), fd.getLength());
                    fd.close();
                    mp.setLooping(true);
                    mp.setVolume(1f, 1f);
                    mp.prepare();
                    mp.start();
                    return;
                } catch (Exception e) {
                    try { if (mp != null) { mp.release(); } } catch (Exception ignored) { }
                    mp = null;
                }
                // fallback: the phone's own alarm sound
                try {
                    Uri u = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
                    if (u == null) u = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
                    ring = RingtoneManager.getRingtone(OrderAlertService.this, u);
                    if (ring == null) return;
                    ring.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
                    if (Build.VERSION.SDK_INT >= 28) ring.setLooping(true);
                    ring.play();
                } catch (Exception ignored) { }
            }
        });
        // never ring longer than 2 minutes
        ui.postDelayed(new Runnable() { @Override public void run() { stopRing(); } }, 120000);
    }

    private void stopRing() {
        ringing = false;
        ui.removeCallbacks(cycleRun); ui.removeCallbacks(cutRun);
        ui.post(new Runnable() {
            @Override
            public void run() {
                try { if (mp != null) { mp.stop(); mp.release(); mp = null; } } catch (Exception ignored) { mp = null; }
                try { if (ring != null) { ring.stop(); ring = null; } } catch (Exception ignored) { }
            }
        });
    }


    // ---- the alarm sound chosen in Admin > Settings > Sounds ----
    /** Runs on the worker thread: reads the admin's sound settings for this kind of alert and prepares the sound file. */
    private void planRing(String kind, String role, String token, String base) throws Exception {
        planSet = false; planMute = false; planFile = null; planPlayMs = 0; planGapMs = 0;
        JSONObject ev;
        long now = System.currentTimeMillis();
        if (cfgCache != null && now - cfgAt < 20000) ev = cfgCache;
        else { String body = httpJson("GET", base + "/api/sounds-config?t=" + now, token, null); if (body == null) return; ev = new JSONObject(body).getJSONObject("events"); cfgCache = ev; cfgAt = now; }
        JSONObject c = ev.optJSONObject(kind);
        if (c == null) return;
        planSet = true;
        if (c.optInt("on", 1) == 0) { planMute = true; return; }
        JSONObject roles = c.optJSONObject("roles");
        if (roles != null && roles.has(role) && roles.optInt(role, 1) == 0) { planMute = true; return; }
        planPlayMs = Math.max(0, c.optInt("secs", 0)) * 1000L;
        planGapMs = Math.max(0, c.optInt("rep", 0)) * 1000L;
        String file = c.optString("file", ""), orig = c.optString("original", "");
        if (file.isEmpty()) file = orig.isEmpty() ? "siren" : orig;
        if (file.equals("siren")) planFile = sirenFile();
        else planFile = downloadSound(base, file);
    }

    private File sirenFile() {
        try {
            File f = new File(getCacheDir(), "siren.wav");
            if (f.exists() && f.length() > 1000) return f;
            int rate = 22050; java.io.ByteArrayOutputStream pcm = new java.io.ByteArrayOutputStream();
            for (int i = 0; i < 3; i++) {
                int[] hz = {950, 650};
                for (int h : hz) {
                    int n = (int) (rate * 0.18), gap = (int) (rate * 0.02);
                    for (int j = 0; j < n; j++) { short v = (short) (((int) (j * 2.0 * h / rate) % 2 == 0) ? 14000 : -14000); pcm.write(v & 0xff); pcm.write((v >> 8) & 0xff); }
                    for (int j = 0; j < gap; j++) { pcm.write(0); pcm.write(0); }
                }
            }
            byte[] d = pcm.toByteArray(); int len = d.length;
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write("RIFF".getBytes()); w32(o, 36 + len); o.write("WAVEfmt ".getBytes()); w32(o, 16); w16(o, 1); w16(o, 1); w32(o, rate); w32(o, rate * 2); w16(o, 2); w16(o, 16); o.write("data".getBytes()); w32(o, len); o.write(d);
            FileOutputStream fo = new FileOutputStream(f); fo.write(o.toByteArray()); fo.close();
            return f;
        } catch (Exception e) { return null; }
    }
    private static void w32(java.io.ByteArrayOutputStream o, int v) { o.write(v & 0xff); o.write((v >> 8) & 0xff); o.write((v >> 16) & 0xff); o.write((v >> 24) & 0xff); }
    private static void w16(java.io.ByteArrayOutputStream o, int v) { o.write(v & 0xff); o.write((v >> 8) & 0xff); }

    private File downloadSound(String base, String file) {
        try {
            if (!file.matches("^sounds/[A-Za-z0-9_./-]+$") || file.contains("..")) return null;
            File f = new File(getCacheDir(), "snd_" + file.replaceAll("[^A-Za-z0-9._-]", "_"));
            if (f.exists() && f.length() > 500) return f;
            HttpURLConnection c = (HttpURLConnection) new URL(base + "/staff/" + file).openConnection();
            c.setConnectTimeout(8000); c.setReadTimeout(12000);
            if (c.getResponseCode() != 200) return null;
            File tmp = new File(getCacheDir(), f.getName() + ".tmp");
            InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(tmp);
            byte[] buf = new byte[8192]; int n; while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.close(); in.close();
            if (tmp.length() < 500) { tmp.delete(); return null; }
            if (!tmp.renameTo(f)) return null;
            return f;
        } catch (Exception e) { return null; }
    }

    /** Main thread: plays the chosen sound, waits the chosen repeat time, plays again, until the app is opened (or 2 minutes). */
    private void playCycle() {
        if (!ringing || planFile == null) return;
        try {
            try { if (mp != null) { mp.stop(); mp.release(); } } catch (Exception ignored) { }
            mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            mp.setDataSource(planFile.getAbsolutePath());
            mp.setLooping(false);
            mp.setVolume(1f, 1f);
            mp.prepare();
            final long gap = planGapMs > 0 ? planGapMs : 3000;   // asleep, the alarm keeps repeating until the app is opened
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() { @Override public void onCompletion(MediaPlayer m) { ui.removeCallbacks(cutRun); ui.removeCallbacks(cycleRun); if (ringing) ui.postDelayed(cycleRun, gap); } });
            mp.start();
            ui.removeCallbacks(cutRun);
            if (planPlayMs > 0) ui.postDelayed(cutRun, planPlayMs);
        } catch (Exception e) {
            planFile = null;   // could not play it: fall back to the built-in alarm
            ringing = false; startRing();
        }
    }

    private void cutPlayer() {
        try { if (mp != null && mp.isPlaying()) mp.stop(); } catch (Exception ignored) { }
        ui.removeCallbacks(cycleRun);
        if (ringing) ui.postDelayed(cycleRun, planGapMs > 0 ? planGapMs : 3000);
    }

    // ---- texts from this tablet's SIM, sent from the background so a sleeping tablet still sends them ----
    private String httpJson(String method, String url, String token, String bodyJson) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000); c.setReadTimeout(8000); c.setRequestMethod(method);
        c.setRequestProperty("Authorization", "Bearer " + token);
        if (bodyJson != null) { c.setDoOutput(true); c.setRequestProperty("Content-Type", "application/json"); OutputStream os = c.getOutputStream(); os.write(bodyJson.getBytes("UTF-8")); os.close(); }
        int code = c.getResponseCode();
        if (code != 200) return null;
        StringBuilder sb = new StringBuilder(); BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8")); String line;
        while ((line = br.readLine()) != null) sb.append(line);
        br.close(); return sb.toString();
    }

    private boolean sendOneSms(String id, String phone, String body, String[] err) {
        try {
            SmsManager sm = Build.VERSION.SDK_INT >= 31 ? getSystemService(SmsManager.class) : SmsManager.getDefault();
            ArrayList<String> parts = sm.divideMessage(body);
            final int total = parts.size();
            final String action = "com.bpk.staff.BGSMS_" + id + "_" + System.nanoTime();
            final CountDownLatch latch = new CountDownLatch(total);
            final boolean[] bad = {false};
            BroadcastReceiver rec = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) { if (getResultCode() != android.app.Activity.RESULT_OK) bad[0] = true; latch.countDown(); }
            };
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(rec, new IntentFilter(action), Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(rec, new IntentFilter(action));
            try {
                ArrayList<PendingIntent> sent = new ArrayList<>();
                for (int i = 0; i < total; i++) { Intent in = new Intent(action); in.setPackage(getPackageName()); sent.add(PendingIntent.getBroadcast(this, i, in, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)); }
                sm.sendMultipartTextMessage(phone, null, parts, sent, null);
                if (!latch.await(40, TimeUnit.SECONDS)) { err[0] = "no answer from phone"; return false; }
            } finally { try { unregisterReceiver(rec); } catch (Exception ignored) { } }
            if (bad[0]) { err[0] = "the phone could not send it"; return false; }
            return true;
        } catch (SecurityException e) { err[0] = "text permission missing"; return false; }
        catch (Exception e) { err[0] = e.getMessage() == null ? "error" : e.getMessage(); return false; }
    }

    private void smsStep() throws Exception {
        SharedPreferences prefs = getSharedPreferences("bpk", MODE_PRIVATE);
        if (!prefs.getBoolean("sms_bg", false)) return;                      // this tablet is not the one that sends texts
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) return;
        String token = prefs.getString("alert_token", ""); if (token.isEmpty()) return;
        String base = prefs.getString("server", "https://mybpk.com");
        for (int n = 0; n < 5 && running; n++) {
            String res = httpJson("GET", base + "/api/sms/pending?limit=1", token, null);
            if (res == null) return;
            JSONObject root = new JSONObject(res); JSONArray ms = root.optJSONArray("messages");
            if (ms == null || ms.length() == 0) return;
            JSONObject m = ms.getJSONObject(0); int id = m.getInt("id");
            String[] err = {""};
            boolean ok = sendOneSms(String.valueOf(id), m.optString("phone"), m.optString("body"), err);
            JSONObject r = new JSONObject(); r.put("ok", ok); r.put("error", err[0]);
            httpJson("POST", base + "/api/sms/" + id + "/result", token, r.toString());
            try { Thread.sleep(Math.max(1, root.optInt("gap", 4)) * 1000L); } catch (InterruptedException e) { return; }
        }
    }

    private void poll() throws Exception {
        SharedPreferences prefs = getSharedPreferences("bpk", MODE_PRIVATE);
        String token = prefs.getString("alert_token", "");
        if (token.isEmpty()) { if (System.currentTimeMillis() < testUntil) return; stopSelf(); return; }
        String base = prefs.getString("server", "https://mybpk.com");
        HttpURLConnection c = (HttpURLConnection) new URL(base + "/api/online/ping").openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("Authorization", "Bearer " + token);
        int code = c.getResponseCode();
        if (code == 401 || code == 403) { prefs.edit().remove("alert_token").apply(); stopSelf(); return; }
        if (code != 200) return;
        StringBuilder sb = new StringBuilder();
        BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
        String line;
        while ((line = br.readLine()) != null) sb.append(line);
        br.close();
        JSONObject root = new JSONObject(sb.toString());
        JSONArray arr = root.getJSONArray("ids");
        Set<String> now = new HashSet<>();
        String title = "NEW ONLINE ORDER", text = "";
        boolean fresh = false;
        String kind = "order";
        String rt = root.optString("title", "");
        String role = rt.contains("KITCHEN") ? "kitchen" : rt.contains("DRINKS") ? "drinks" : root.optString("role", "").equals("waiter") ? "waiter" : "cashier";
        int fo = 0;
        for (int i = 0; i < arr.length(); i++) { String k = "o" + arr.getInt(i); now.add(k); if (!known.contains(k)) { fresh = true; fo++; } }
        if (fo > 0) text = arr.length() > 1 ? arr.length() + " online orders are waiting. Tap to open." : "An online order is waiting. Tap to open.";
        // kitchen service, customer calls, bill and GCash requests (older servers do not send 'alerts')
        JSONArray al = root.optJSONArray("alerts");
        if (al != null) {
            for (int i = 0; i < al.length(); i++) {
                JSONObject a = al.getJSONObject(i); String k = a.optString("key", "");
                if (k.isEmpty()) continue;
                now.add(k);
                if (!known.contains(k)) { fresh = true; title = a.optString("title", "BPK"); text = a.optString("text", "Tap to open."); kind = k.startsWith("s") ? "service" : (title.contains("BILL") || title.contains("GCASH") ? "bill" : "call"); }
            }
        }
        if (fresh && !first && !MainActivity.inFront) { try { planRing(kind, role, token, base); } catch (Exception e) { planSet = false; } newOrder(title, text); }
        if ((now.isEmpty() || MainActivity.inFront) && System.currentTimeMillis() > testUntil) { stopRing(); if (now.isEmpty()) ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).cancel(12); }
        known.clear();
        known.addAll(now);
        first = false;
    }
}
