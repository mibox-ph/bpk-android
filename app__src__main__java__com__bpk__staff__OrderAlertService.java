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
        else if (test) { testUntil = System.currentTimeMillis() + 12000; startRing(); ui.postDelayed(new Runnable() { @Override public void run() { stopRing(); } }, 12000); }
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
        ui.post(new Runnable() {
            @Override
            public void run() {
                try { if (mp != null) { mp.stop(); mp.release(); mp = null; } } catch (Exception ignored) { mp = null; }
                try { if (ring != null) { ring.stop(); ring = null; } } catch (Exception ignored) { }
            }
        });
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
                if (!known.contains(k)) { fresh = true; title = a.optString("title", "BPK"); text = a.optString("text", "Tap to open."); }
            }
        }
        if (fresh && !first && !MainActivity.inFront) newOrder(title, text);
        if ((now.isEmpty() || MainActivity.inFront) && System.currentTimeMillis() > testUntil) { stopRing(); if (now.isEmpty()) ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).cancel(12); }
        known.clear();
        known.addAll(now);
        first = false;
    }
}
