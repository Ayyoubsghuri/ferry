package app.ferry;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.Size;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A small Ferry island at the top of the screen while you're in other apps (Gallery, Files…).
 * Tap it and it opens over the app: your latest photos and videos and your devices. Pick
 * photos, tap a device, and they're sent through the Ferry server running on this phone,
 * without leaving the app you're in.
 *
 * Needs "Display over other apps". Shown only while Ferry's own screen isn't open.
 */
final class Bubble {
    private static final String PREFS = "ferry";
    private static final String KEY = "bubble";
    private static final int MAX_MEDIA = 24;

    private static Bubble instance;

    static boolean canDraw(Context ctx) {
        return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(ctx);
    }

    static boolean enabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false);
    }

    static void setEnabled(Context ctx, boolean on) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply();
        update(ctx);
    }

    private static volatile boolean appVisible;

    /** Ferry's own screen came to the front (hide) or went away (show). */
    static void setAppVisible(Context ctx, boolean visible) {
        appVisible = visible;
        update(ctx);
    }

    /** Shows or hides the bubble to match the setting, the permission and Ferry's screen. */
    static void update(final Context any) {
        final Context ctx = any.getApplicationContext();
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                boolean want = enabled(ctx) && canDraw(ctx) && !appVisible;
                if (want && instance == null) {
                    instance = new Bubble(ctx);
                    instance.show();
                } else if (!want && instance != null) {
                    instance.remove();
                    instance = null;
                }
            }
        });
    }

    // ---------------------------------------------------------------------------------

    private final Context ctx;
    private final WindowManager wm;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private WindowManager.LayoutParams lp;
    private boolean open;
    private boolean busy;

    // panel parts
    private LinearLayout panel;
    private LinearLayout mediaRow;
    private LinearLayout deviceRow;
    private TextView status;
    private final Set<Uri> picked = new LinkedHashSet<>();

    private Bubble(Context ctx) {
        this.ctx = ctx;
        this.wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics()));
    }

    private static GradientDrawable round(int color, float radiusPx) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusPx);
        return g;
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    @SuppressWarnings("deprecation")
    private void show() {
        root = new FrameLayout(ctx);
        lp = new WindowManager.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.y = dp(6);
        root.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_OUTSIDE && open && !busy) collapse();
                return false;
            }
        });
        buildPill();
        try {
            wm.addView(root, lp);
        } catch (Exception e) {
            root = null; // permission revoked meanwhile
        }
    }

    private void remove() {
        if (root != null) {
            try {
                wm.removeView(root);
            } catch (Exception ignored) {
            }
        }
        root = null;
    }

    private void relayout() {
        if (root == null) return;
        try {
            wm.updateViewLayout(root, lp);
        } catch (Exception ignored) {
        }
    }

    /** The resting state: a small black pill. Tap to open, swipe up to hide until next time. */
    private void buildPill() {
        open = false;
        root.removeAllViews();
        LinearLayout pill = new LinearLayout(ctx);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(6), dp(5), dp(14), dp(5));
        pill.setBackground(round(Color.BLACK, dp(20)));
        pill.setElevation(dp(6));

        ImageView icon = new ImageView(ctx);
        icon.setImageResource(ctx.getApplicationInfo().icon);
        pill.addView(icon, new LinearLayout.LayoutParams(dp(26), dp(26)));
        TextView t = text("Send with Ferry", 13, Color.WHITE, true);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(-2, -2);
        tl.leftMargin = dp(8);
        pill.addView(t, tl);

        final float[] downY = {0};
        pill.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        downY[0] = e.getRawY();
                        v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90).start();
                        return true;
                    case MotionEvent.ACTION_UP:
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                        if (downY[0] - e.getRawY() > dp(24)) {
                            hideForNow();
                        } else {
                            expand();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                        return true;
                }
                return false;
            }
        });
        root.addView(pill, new FrameLayout.LayoutParams(-2, -2));
        lp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
        relayout();
        pill.setAlpha(0f);
        pill.setScaleX(0.6f);
        pill.animate().alpha(1f).scaleX(1f).setDuration(260).start();
    }

    /** Swiped away: gone until Ferry's screen is opened and closed again. */
    private void hideForNow() {
        remove();
        instance = null;
    }

    private void expand() {
        open = true;
        picked.clear();
        root.removeAllViews();
        panel = new LinearLayout(ctx);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(14), dp(12), dp(14), dp(14));
        panel.setBackground(round(Color.BLACK, dp(28)));
        panel.setElevation(dp(10));

        // header
        LinearLayout head = new LinearLayout(ctx);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("Send with Ferry", 15, Color.WHITE, true);
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        TextView close = text("✕", 18, 0x99FFFFFF, false);
        close.setPadding(dp(10), dp(2), dp(4), dp(2));
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!busy) collapse();
            }
        });
        head.addView(close);
        panel.addView(head);

        // latest photos and videos
        HorizontalScrollView ms = new HorizontalScrollView(ctx);
        ms.setHorizontalScrollBarEnabled(false);
        mediaRow = new LinearLayout(ctx);
        ms.addView(mediaRow);
        LinearLayout.LayoutParams msl = new LinearLayout.LayoutParams(-1, dp(84));
        msl.topMargin = dp(10);
        panel.addView(ms, msl);

        TextView to = text("Tap a device to send", 12, 0x99FFFFFF, false);
        LinearLayout.LayoutParams tol = new LinearLayout.LayoutParams(-2, -2);
        tol.topMargin = dp(10);
        panel.addView(to, tol);

        HorizontalScrollView ds = new HorizontalScrollView(ctx);
        ds.setHorizontalScrollBarEnabled(false);
        deviceRow = new LinearLayout(ctx);
        ds.addView(deviceRow);
        LinearLayout.LayoutParams dsl = new LinearLayout.LayoutParams(-1, -2);
        dsl.topMargin = dp(6);
        panel.addView(ds, dsl);

        status = text("", 12.5f, 0xCCFFFFFF, false);
        status.setVisibility(View.GONE);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-1, -2);
        sl.topMargin = dp(10);
        panel.addView(status, sl);

        int w = Math.min(ctx.getResources().getDisplayMetrics().widthPixels - dp(16), dp(440));
        root.addView(panel, new FrameLayout.LayoutParams(w, -2));
        lp.width = w;
        relayout();
        panel.setAlpha(0f);
        panel.setScaleX(0.4f);
        panel.setScaleY(0.3f);
        panel.setPivotY(0);
        panel.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(320)
                .setInterpolator(new android.view.animation.OvershootInterpolator(1.1f)).start();

        loadMedia();
        loadDevices();
    }

    private void collapse() {
        if (root == null) return;
        buildPill();
    }

    private void setStatus(final String s) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (status == null) return;
                status.setVisibility(s == null || s.isEmpty() ? View.GONE : View.VISIBLE);
                status.setText(s);
            }
        });
    }

    // ---------- media ----------

    private void loadMedia() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<Uri> uris = recentMedia();
                final List<Bitmap> thumbs = new ArrayList<>();
                for (Uri u : uris) thumbs.add(thumb(u));
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (mediaRow == null) return;
                        if (uris.isEmpty()) {
                            TextView t = text("Open Ferry once and allow photos to see them here", 12.5f, 0x99FFFFFF, false);
                            t.setSingleLine(false);
                            mediaRow.addView(t);
                            return;
                        }
                        for (int i = 0; i < uris.size(); i++) addThumb(uris.get(i), thumbs.get(i));
                    }
                });
            }
        }, "ferry-bubble-media").start();
    }

    private List<Uri> recentMedia() {
        List<Uri> out = new ArrayList<>();
        Uri files = MediaStore.Files.getContentUri("external");
        String[] cols = {MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.MEDIA_TYPE};
        String sel = MediaStore.Files.FileColumns.MEDIA_TYPE + " IN ("
                + MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE + "," + MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO + ")";
        try (Cursor c = ctx.getContentResolver().query(files, cols, sel, null,
                MediaStore.Files.FileColumns.DATE_ADDED + " DESC")) {
            if (c == null) return out;
            while (c.moveToNext() && out.size() < MAX_MEDIA) {
                long id = c.getLong(0);
                boolean video = c.getInt(1) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO;
                Uri base = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
                out.add(ContentUris.withAppendedId(base, id));
            }
        } catch (Exception ignored) {
            // no permission to read photos
        }
        return out;
    }

    @SuppressWarnings("deprecation")
    private Bitmap thumb(Uri u) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                return ctx.getContentResolver().loadThumbnail(u, new Size(dp(80), dp(80)), null);
            }
            long id = ContentUris.parseId(u);
            if (u.toString().contains("/video/")) {
                return MediaStore.Video.Thumbnails.getThumbnail(ctx.getContentResolver(), id, MediaStore.Video.Thumbnails.MINI_KIND, null);
            }
            return MediaStore.Images.Thumbnails.getThumbnail(ctx.getContentResolver(), id, MediaStore.Images.Thumbnails.MINI_KIND, null);
        } catch (Exception e) {
            return null;
        }
    }

    private void addThumb(final Uri u, Bitmap bmp) {
        final FrameLayout cell = new FrameLayout(ctx);
        final ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        if (bmp != null) iv.setImageBitmap(bmp);
        else iv.setBackgroundColor(0xFF333333);
        iv.setClipToOutline(true);
        iv.setBackground(round(0xFF222222, dp(14)));
        cell.addView(iv, new FrameLayout.LayoutParams(-1, -1));
        final TextView check = text("✓", 13, Color.WHITE, true);
        check.setGravity(Gravity.CENTER);
        check.setBackground(round(0xFF34C27A, dp(11)));
        check.setVisibility(View.GONE);
        FrameLayout.LayoutParams cl = new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP | Gravity.END);
        cl.setMargins(0, dp(4), dp(4), 0);
        cell.addView(check, cl);
        cell.setPadding(dp(2), dp(2), dp(2), dp(2));
        cell.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (busy) return;
                boolean on = !picked.contains(u);
                if (on) picked.add(u);
                else picked.remove(u);
                check.setVisibility(on ? View.VISIBLE : View.GONE);
                cell.setBackground(on ? round(0xFF5CC2A2, dp(16)) : null);
                cell.animate().scaleX(on ? 0.92f : 1f).scaleY(on ? 0.92f : 1f).setDuration(120).start();
                setStatus(picked.isEmpty() ? "" : picked.size() + (picked.size() == 1 ? " picked" : " picked"));
            }
        });
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(dp(80), dp(80));
        l.rightMargin = dp(6);
        mediaRow.addView(cell, l);
    }

    // ---------- devices ----------

    private void loadDevices() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<JSONObject> list = new ArrayList<>();
                try {
                    JSONObject d = new JSONObject(http("GET", "api/devices", null, null));
                    JSONArray paired = d.optJSONArray("paired");
                    if (paired != null) for (int i = 0; i < paired.length(); i++) {
                        JSONObject p = paired.getJSONObject(i);
                        if (p.optBoolean("online")) list.add(p);
                    }
                    JSONArray nearby = d.optJSONArray("nearby");
                    if (nearby != null) for (int i = 0; i < nearby.length(); i++) list.add(nearby.getJSONObject(i));
                } catch (Exception ignored) {
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (deviceRow == null) return;
                        if (list.isEmpty()) {
                            deviceRow.addView(text("No devices found on this Wi‑Fi", 13, 0x99FFFFFF, false));
                            return;
                        }
                        for (JSONObject d : list) addDevice(d);
                    }
                });
            }
        }, "ferry-bubble-devices").start();
    }

    private void addDevice(final JSONObject d) {
        final String name = d.optString("name", "Device");
        LinearLayout chip = new LinearLayout(ctx);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setPadding(dp(6), dp(6), dp(14), dp(6));
        chip.setBackground(round(0xFF1E1E1E, dp(22)));
        TextView av = text(name.trim().isEmpty() ? "?" : name.trim().substring(0, 1).toUpperCase(), 14, Color.WHITE, true);
        av.setGravity(Gravity.CENTER);
        int h = 0;
        for (char ch : name.toCharArray()) h = (h * 31 + ch) % 360;
        av.setBackground(round(Color.HSVToColor(new float[]{h, 0.55f, 0.8f}), dp(15)));
        chip.addView(av, new LinearLayout.LayoutParams(dp(30), dp(30)));
        TextView n = text(name, 13.5f, Color.WHITE, true);
        LinearLayout.LayoutParams nl = new LinearLayout.LayoutParams(-2, -2);
        nl.leftMargin = dp(8);
        chip.addView(n, nl);
        chip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (busy) return;
                if (picked.isEmpty()) {
                    setStatus("Tap a photo first");
                    return;
                }
                send(d.optString("id"), name, new ArrayList<>(picked));
            }
        });
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(-2, -2);
        l.rightMargin = dp(8);
        deviceRow.addView(chip, l);
    }

    // ---------- sending (through the Ferry server on this phone) ----------

    private void send(final String deviceId, final String name, final List<Uri> uris) {
        busy = true;
        setStatus("Connecting to " + name + "…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    ContentResolver cr = ctx.getContentResolver();
                    JSONArray files = new JSONArray();
                    List<Long> sizes = new ArrayList<>();
                    for (Uri u : uris) {
                        String fname = "photo";
                        long size = -1;
                        try (Cursor c = cr.query(u, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                            if (c != null && c.moveToFirst()) {
                                if (!c.isNull(0)) fname = c.getString(0);
                                if (!c.isNull(1)) size = c.getLong(1);
                            }
                        }
                        if (size < 0) throw new Exception("Couldn't read " + fname);
                        String type = cr.getType(u);
                        files.put(new JSONObject().put("name", fname).put("size", size).put("storedSize", size)
                                .put("type", type == null ? "" : type));
                        sizes.add(size);
                    }
                    JSONObject share = new JSONObject(http("POST", "api/t", null, new JSONObject()
                            .put("text", "").put("expiresMinutes", 60).put("files", files).toString()));
                    String code = share.getString("code"), owner = share.getString("owner");
                    JSONArray made = share.getJSONArray("files");
                    long total = 0, done = 0;
                    for (long s : sizes) total += s;
                    for (int i = 0; i < uris.size(); i++) {
                        done = upload(code, owner, made.getJSONObject(i).getString("id"), uris.get(i), sizes.get(i), done, total);
                    }
                    setStatus("Waiting for " + name + "…");
                    JSONObject out = new JSONObject(http("POST", "api/send", null, new JSONObject()
                            .put("code", code).put("owner", owner).put("deviceId", deviceId).toString()));
                    follow(out.getString("id"), name);
                } catch (Exception e) {
                    String m = e.getMessage();
                    finish("Couldn't send: " + (m == null ? "something went wrong" : m), false);
                }
            }
        }, "ferry-bubble-send").start();
    }

    private long upload(String code, String owner, String id, Uri u, long size, long before, long total) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(MainActivity.HOME + "api/t/" + code + "/f/" + id + "?offset=0").openConnection();
        c.setRequestMethod("PUT");
        c.setDoOutput(true);
        c.setRequestProperty("X-Owner", owner);
        c.setRequestProperty("Content-Type", "application/octet-stream");
        c.setFixedLengthStreamingMode(size);
        c.setConnectTimeout(3000);
        c.setReadTimeout(60000);
        long sent = 0;
        try (InputStream in = ctx.getContentResolver().openInputStream(u); OutputStream os = c.getOutputStream()) {
            if (in == null) throw new Exception("Couldn't open the photo");
            byte[] buf = new byte[256 * 1024];
            int n;
            long last = 0;
            while (sent < size && (n = in.read(buf, 0, (int) Math.min(buf.length, size - sent))) > 0) {
                os.write(buf, 0, n);
                sent += n;
                long now = System.currentTimeMillis();
                if (now - last > 300) {
                    last = now;
                    setStatus("Preparing " + (int) ((before + sent) * 100 / Math.max(total, 1)) + "%");
                }
            }
        }
        if (sent != size) throw new Exception("the photo changed while sending");
        int code2 = c.getResponseCode();
        c.disconnect();
        if (code2 != 200) throw new Exception("upload failed (" + code2 + ")");
        return before + sent;
    }

    /** Follows the transfer until the other device has it, refused it or failed. */
    private void follow(String outId, String name) throws Exception {
        long end = System.currentTimeMillis() + 10 * 60 * 1000;
        while (System.currentTimeMillis() < end) {
            Thread.sleep(900);
            JSONArray list = new JSONObject(http("GET", "api/outbox", null, null)).optJSONArray("outgoing");
            if (list == null) continue;
            for (int i = 0; i < list.length(); i++) {
                JSONObject o = list.getJSONObject(i);
                if (!outId.equals(o.optString("id"))) continue;
                String st = o.optString("state");
                switch (st) {
                    case "done":
                        finish(name + " got it ✓", true);
                        return;
                    case "declined":
                        finish(name + " refused", false);
                        return;
                    case "failed":
                    case "cancelled":
                        finish("Didn't go through: " + o.optString("error", st), false);
                        return;
                    case "accepted":
                    case "saving":
                        setStatus("Sending to " + name + " " + (int) (o.optDouble("progress", 0) * 100) + "%");
                        break;
                    default:
                        setStatus("Waiting for " + name + " to accept…");
                }
            }
        }
        finish("Still waiting. Check Ferry for the result.", false);
    }

    private void finish(String msg, boolean ok) {
        setStatus(msg);
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                busy = false;
                if (open) collapse();
            }
        }, ok ? 1800 : 3500);
    }

    private static String http(String method, String path, String owner, String json) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(MainActivity.HOME + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(3000);
        c.setReadTimeout(20000);
        if (owner != null) c.setRequestProperty("X-Owner", owner);
        if (json != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = c.getOutputStream()) {
                os.write(json.getBytes("UTF-8"));
            }
        }
        int code = c.getResponseCode();
        InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        if (in != null) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            in.close();
        }
        c.disconnect();
        String body = b.toString("UTF-8");
        if (code >= 400) {
            String msg = body;
            try {
                msg = new JSONObject(body).optString("error", body);
            } catch (Exception ignored) {
            }
            throw new Exception(msg);
        }
        return body;
    }
}
