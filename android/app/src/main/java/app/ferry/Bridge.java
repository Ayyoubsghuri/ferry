package app.ferry;

import android.app.DownloadManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Exposed to the web UI as window.FerryAndroid. */
final class Bridge {
    private final MainActivity act;
    private final Map<String, Saver> saves = new HashMap<>();
    private int nextId = 1;

    Bridge(MainActivity act) {
        this.act = act;
    }

    // ---- Saving files the web UI unlocked (encrypted shares) ----

    @JavascriptInterface
    public synchronized String beginSave(String name, String mime) {
        if (!(act.isHomePage() || act.isJoinedPage())) return ""; // not for pages from other devices
        try {
            String id = String.valueOf(nextId++);
            saves.put(id, Saver.open(act, name, mime));
            return id;
        } catch (Exception e) {
            toast("Couldn't save: " + e.getMessage());
            return "";
        }
    }

    @JavascriptInterface
    public synchronized void appendChunk(String id, String base64) {
        if (!(act.isHomePage() || act.isJoinedPage())) return; // not for pages from other devices
        Saver s = saves.get(id);
        if (s == null) return;
        try {
            s.out.write(Base64.decode(base64, Base64.DEFAULT));
        } catch (Exception e) {
            s.abort();
            saves.remove(id);
            toast("Couldn't save: " + e.getMessage());
        }
    }

    @JavascriptInterface
    public synchronized void finishSave(String id) {
        if (!(act.isHomePage() || act.isJoinedPage())) return; // not for pages from other devices
        Saver s = saves.remove(id);
        if (s == null) return;
        try {
            s.finish();
            toast("Saved " + s.name + " to Downloads/Ferry");
        } catch (Exception e) {
            s.abort();
            toast("Couldn't save: " + e.getMessage());
        }
    }

    // ---- Handing files to the system share sheet (Quick Share / AirDrop, other apps) ----

    private final ArrayList<File> shareFiles = new ArrayList<>();
    private FileOutputStream shareOut;

    /** Starts a new batch: forgets files staged for an earlier share. */
    @JavascriptInterface
    public synchronized boolean shareReset() {
        if (!act.isHomePage()) return false; // not for pages from other devices
        closeShareOut();
        shareFiles.clear();
        deleteTree(ShareProvider.root(act));
        return true;
    }

    /** Starts staging one file; returns false if it can't be written. */
    @JavascriptInterface
    public synchronized boolean shareBegin(String name) {
        if (!act.isHomePage()) return false; // not for pages from other devices
        closeShareOut();
        try {
            String clean = (name == null || name.trim().isEmpty() ? "file" : name)
                    .replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").trim();
            File dir = new File(ShareProvider.root(act), String.valueOf(shareFiles.size()));
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File f = new File(dir, clean);
            shareOut = new FileOutputStream(f);
            shareFiles.add(f);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @JavascriptInterface
    public synchronized boolean shareAppend(String base64) {
        if (!act.isHomePage()) return false; // not for pages from other devices
        if (shareOut == null) return false;
        try {
            shareOut.write(Base64.decode(base64, Base64.DEFAULT));
            return true;
        } catch (Exception e) {
            closeShareOut();
            return false;
        }
    }

    /** Opens the system share sheet with the staged files (and optional text). */
    @JavascriptInterface
    public synchronized void shareLaunch(final String text) {
        if (!act.isHomePage()) return; // not for pages from other devices
        closeShareOut();
        final ArrayList<Uri> uris = new ArrayList<>();
        for (File f : shareFiles) uris.add(ShareProvider.uriFor(f.getParentFile().getName(), f.getName()));
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    Intent send;
                    if (uris.isEmpty()) {
                        send = new Intent(Intent.ACTION_SEND).setType("text/plain");
                    } else if (uris.size() == 1) {
                        send = new Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.get(0))
                                .setType(act.getContentResolver().getType(uris.get(0)));
                    } else {
                        send = new Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                                .setType("*/*");
                    }
                    if (text != null && !text.isEmpty()) send.putExtra(Intent.EXTRA_TEXT, text);
                    if (!uris.isEmpty()) {
                        ClipData clip = ClipData.newRawUri("", uris.get(0));
                        for (int i = 1; i < uris.size(); i++) clip.addItem(new ClipData.Item(uris.get(i)));
                        send.setClipData(clip);
                        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    }
                    act.startActivity(Intent.createChooser(send, "Share with Quick Share, AirDrop or an app"));
                } catch (Exception e) {
                    toast("Couldn't open the share menu: " + e.getMessage());
                }
            }
        });
    }

    private void closeShareOut() {
        if (shareOut != null) {
            try {
                shareOut.close();
            } catch (Exception ignored) {
            }
            shareOut = null;
        }
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    // ---- Touch to send (NFC) ----

    @JavascriptInterface
    public boolean tapSupported() {
        if (!act.isHomePage()) return false; // not for pages from other devices
        return TapReader.supported(act);
    }

    @JavascriptInterface
    public boolean tapEnabled() {
        if (!act.isHomePage()) return false; // not for pages from other devices
        return TapReader.enabled(act);
    }

    /** On while Send has something picked: touching another phone with Ferry sends it there. */
    @JavascriptInterface
    public void setTapReady(final boolean ready) {
        if (!act.isHomePage()) return; // not for pages from other devices
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                act.tap.setWanted(ready);
            }
        });
    }

    @JavascriptInterface
    public void openNfcSettings() {
        if (!act.isHomePage()) return; // not for pages from other devices
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    act.startActivity(new Intent(Settings.ACTION_NFC_SETTINGS));
                } catch (Exception e) {
                    act.startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
                }
            }
        });
    }

    // ---- The bubble over other apps (Gallery…) ----

    @JavascriptInterface
    public boolean bubbleEnabled() {
        if (!act.isHomePage()) return false; // not for pages from other devices
        return Bubble.enabled(act) && Bubble.canDraw(act);
    }

    @JavascriptInterface
    public void setBubbleEnabled(final boolean on) {
        if (!act.isHomePage()) return; // not for pages from other devices
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (on) act.enableBubble();
                else Bubble.setEnabled(act, false);
            }
        });
    }

    // ---- Files shared to Ferry from other apps ----

    @JavascriptInterface
    public String sharedItems() {
        if (!(act.isHomePage() || act.isJoinedPage())) return ""; // not for pages from other devices
        return act.inbox.describe();
    }

    @JavascriptInterface
    public String readShared(int index, double offset, int max) {
        if (!(act.isHomePage() || act.isJoinedPage())) return ""; // not for pages from other devices
        try {
            return act.inbox.read(index, (long) offset, max);
        } catch (Exception e) {
            // "" means end of file, so a failed read used to turn into an empty file.
            // Tell the page it failed instead.
            String m = e.getMessage();
            return "!" + (m == null || m.isEmpty() ? e.getClass().getSimpleName() : m);
        }
    }

    @JavascriptInterface
    public void clearShared() {
        if (!(act.isHomePage() || act.isJoinedPage())) return; // not for pages from other devices
        act.inbox.clear();
    }

    // ---- Clipboard, Downloads, hotspot ----

    @JavascriptInterface
    public String getClipboard() {
        if (!act.isHomePage()) return ""; // not for pages from other devices
        final String[] out = {""};
        final CountDownLatch done = new CountDownLatch(1);
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                    ClipData clip = cm.getPrimaryClip();
                    if (clip != null && clip.getItemCount() > 0) {
                        CharSequence t = clip.getItemAt(0).coerceToText(act);
                        if (t != null) out[0] = t.toString();
                    }
                } catch (Exception ignored) {
                }
                done.countDown();
            }
        });
        try {
            done.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        return out[0];
    }

    @JavascriptInterface
    public void setClipboard(final String text) {
        if (!act.isHomePage()) return; // not for pages from other devices
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("Ferry", text));
            }
        });
    }

    @JavascriptInterface
    public void openDownloads() {
        if (!(act.isHomePage() || act.isJoinedPage())) return; // not for pages from other devices
        try {
            act.startActivity(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            toast("Open the Files app and look in Downloads/Ferry");
        }
    }

    @JavascriptInterface
    public boolean hotspotSupported() {
        if (!act.isHomePage()) return false; // not for pages from other devices
        return Hotspot.supported();
    }

    @JavascriptInterface
    public String hotspotState() {
        if (!act.isHomePage()) return ""; // not for pages from other devices
        return act.hotspot.state();
    }

    @JavascriptInterface
    public void startHotspot() {
        if (!act.isHomePage()) return; // not for pages from other devices
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                act.startHotspotWithPermission();
            }
        });
    }

    @JavascriptInterface
    public void stopHotspot() {
        if (!act.isHomePage()) return; // not for pages from other devices
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                act.hotspot.stop();
            }
        });
    }

    // ---- Hotspot join ----

    @JavascriptInterface
    public void joinHotspot(final String ssid, final String pass, final String url) {
        if (!act.isHomePage()) return; // not for pages from other devices
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                act.joinHotspot(ssid, pass, url);
            }
        });
    }

    @JavascriptInterface
    public void leaveHotspot() {
        if (!(act.isHomePage() || act.isJoinedPage())) return; // not for pages from other devices
        act.leaveHotspot(true);
    }

    @JavascriptInterface
    public boolean joinedHotspot() {
        return act.joined;
    }

    // ---- Appearance ----

    @JavascriptInterface
    public void setDarkMode(final boolean dark) {
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                act.applyTheme(dark);
            }
        });
    }

    // ---- Background running ----

    @JavascriptInterface
    public boolean batteryRestricted() {
        if (!act.isHomePage()) return false; // not for pages from other devices
        if (Build.VERSION.SDK_INT < 23) return false;
        PowerManager pm = (PowerManager) act.getSystemService(Context.POWER_SERVICE);
        return !pm.isIgnoringBatteryOptimizations(act.getPackageName());
    }

    @JavascriptInterface
    public void requestBatteryExemption() {
        if (!act.isHomePage()) return; // not for pages from other devices
        if (Build.VERSION.SDK_INT < 23) return;
        try {
            act.startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + act.getPackageName())));
        } catch (Exception e) {
            try {
                act.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
                toast("Open Settings → Apps → Ferry → Battery and choose Unrestricted");
            }
        }
    }

    @JavascriptInterface
    public boolean startOnBoot() {
        if (!act.isHomePage()) return false; // not for pages from other devices
        return act.getSharedPreferences(BootReceiver.PREFS, Context.MODE_PRIVATE).getBoolean(BootReceiver.KEY, true);
    }

    @JavascriptInterface
    public void setStartOnBoot(boolean on) {
        if (!act.isHomePage()) return; // not for pages from other devices
        act.getSharedPreferences(BootReceiver.PREFS, Context.MODE_PRIVATE).edit().putBoolean(BootReceiver.KEY, on).apply();
    }

    private void toast(final String msg) {
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(act, msg, Toast.LENGTH_LONG).show();
            }
        });
    }
}
