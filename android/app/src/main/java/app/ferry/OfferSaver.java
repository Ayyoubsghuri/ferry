package app.ferry;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Saves the files of an accepted offer one by one into Downloads/Ferry, keeping folders,
 * instead of handing the person a zip to unpack. Runs without the app on screen, so
 * transfers started by touching phones (or from devices set to receive without asking)
 * land even when Ferry is in the background. Reports the result to the Ferry server.
 */
final class OfferSaver {
    private static final String CHANNEL = "received";
    private static final Set<String> started = Collections.synchronizedSet(new HashSet<String>());

    /** Starts saving unless this offer is already being saved. Safe to call from any thread. */
    static void save(final Context any, final JSONObject offer) {
        final String id = offer.optString("id");
        if (id.isEmpty() || !started.add(id)) return;
        final Context ctx = any.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                OfferSaver.saveNow(ctx, offer);
            }
        }, "ferry-save-" + id).start();
    }

    private static void saveNow(Context ctx, JSONObject o) {
        String id = o.optString("id");
        String from = o.optString("fromName", "another device");
        boolean touch = o.optBoolean("byTouch");
        JSONArray files = o.optJSONArray("files");
        int nid = 300 + Math.abs(id.hashCode() % 1000);
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Received files", NotificationManager.IMPORTANCE_DEFAULT));
        }
        String title = (touch ? "Receiving by touch from " : "Receiving from ") + from;
        if (files == null || files.length() == 0) {
            report(id, false, "Nothing to save");
            return;
        }
        long total = 0, done = 0;
        for (int i = 0; i < files.length(); i++) total += Math.max(0, files.optJSONObject(i).optLong("size"));
        Uri single = null;
        try {
            long lastNote = 0;
            for (int i = 0; i < files.length(); i++) {
                JSONObject f = files.getJSONObject(i);
                String name = f.optString("name", "file");
                int slash = name.lastIndexOf('/');
                String dir = slash > 0 ? name.substring(0, slash) : "";
                String base = slash >= 0 ? name.substring(slash + 1) : name;
                long size = f.optLong("size", -1);

                HttpURLConnection c = (HttpURLConnection) new URL(MainActivity.HOME + sourcePath(o, f)).openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(60000);
                int code = c.getResponseCode();
                if (code != 200) throw new Exception(base + ": the sender answered " + code);
                Saver s = Saver.open(ctx, dir, base, f.optString("type", c.getContentType()));
                long got = 0;
                try (InputStream in = c.getInputStream(); OutputStream out = s.out) {
                    byte[] buf = new byte[256 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        got += n;
                        done += n;
                        long now = System.currentTimeMillis();
                        if (now - lastNote > 700) {
                            lastNote = now;
                            nm.notify(nid, progress(ctx, title, (i + 1) + " of " + files.length(), done, total));
                        }
                    }
                } catch (Exception e) {
                    s.abort();
                    throw new Exception(base + " was cut off. Try sending it again.");
                } finally {
                    c.disconnect();
                }
                if (size >= 0 && got != size) {
                    s.abort();
                    throw new Exception(base + " arrived incomplete (" + got + " of " + size + " bytes)");
                }
                s.finish();
                if (files.length() == 1) single = s.uri;
            }
            report(id, true, null);
            String what = files.length() == 1 ? files.getJSONObject(0).optString("name") : files.length() + " files";
            nm.notify(nid, finished(ctx, (touch ? "Received by touch: " : "Received: ") + what,
                    "From " + from + ". Saved to Downloads/Ferry", single));
        } catch (Exception e) {
            String m = e.getMessage() == null ? "The transfer stopped" : e.getMessage();
            report(id, false, m);
            nm.notify(nid, finished(ctx, "Couldn't receive from " + from, m, null));
            started.remove(id); // allow a retry
        }
    }

    /** Where the phone's own Ferry server serves this file: local, or relayed from the sender. */
    private static String sourcePath(JSONObject o, JSONObject f) throws Exception {
        String code = o.getString("code"), fid = f.getString("id");
        if (o.optBoolean("local")) return "api/t/" + code + "/f/" + URLEncoder.encode(fid, "UTF-8");
        String p = "api/remote/file?u=" + URLEncoder.encode(o.getString("url"), "UTF-8")
                + "&code=" + URLEncoder.encode(code, "UTF-8") + "&id=" + URLEncoder.encode(fid, "UTF-8");
        String t = o.optString("token");
        if (!t.isEmpty()) p += "&t=" + URLEncoder.encode(t, "UTF-8");
        return p;
    }

    private static void report(String id, boolean ok, String error) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(MainActivity.HOME + "api/inbox/" + URLEncoder.encode(id, "UTF-8") + "/done").openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(3000);
            c.setReadTimeout(5000);
            c.setRequestProperty("Content-Type", "application/json");
            JSONObject body = new JSONObject().put("ok", ok);
            if (error != null) body.put("error", error);
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.toString().getBytes("UTF-8"));
            }
            c.getResponseCode();
            c.disconnect();
        } catch (Exception ignored) {
        }
    }

    private static Notification.Builder builder(Context ctx) {
        return Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(ctx, CHANNEL) : new Notification.Builder(ctx);
    }

    private static Notification progress(Context ctx, String title, String text, long done, long total) {
        Notification.Builder b = builder(ctx)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
        if (total > 0) b.setProgress(1000, (int) (done * 1000 / total), false);
        else b.setProgress(0, 0, true);
        return b.build();
    }

    private static Notification finished(Context ctx, String title, String text, Uri file) {
        Notification.Builder b = builder(ctx)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true);
        Intent open = file != null
                ? new Intent(Intent.ACTION_VIEW).setData(file).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                : new Intent(ctx, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        int flags = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        b.setContentIntent(PendingIntent.getActivity(ctx, (int) System.currentTimeMillis(), open, flags));
        return b.build();
    }
}
