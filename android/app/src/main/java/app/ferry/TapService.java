package app.ferry;

import android.nfc.cardemulation.HostApduService;
import android.os.Bundle;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;

/**
 * The receiving side of touch to send. When a phone running Ferry (with files picked)
 * touches this one, it selects Ferry's NFC application; this service asks the local Ferry
 * server for a one-time tap token and hands over who we are and where to send.
 *
 * Protocol: SELECT AID -> 2-byte payload length; READ (80 B0 hi lo) -> up to 200 bytes from
 * that offset. Every response ends with 90 00. Only answers while the phone is unlocked.
 */
public class TapService extends HostApduService {
    static final byte[] AID = {(byte) 0xF0, 0x46, 0x45, 0x52, 0x52, 0x59, 0x01}; // F0 "FERRY" 01
    private static final byte[] OK = {(byte) 0x90, 0x00};
    private static final byte[] NOT_FOUND = {0x6A, (byte) 0x82};
    private static final byte[] ERROR = {0x6F, 0x00};
    static final int CHUNK = 200;

    private volatile byte[] payload;

    @Override
    public byte[] processCommandApdu(byte[] apdu, Bundle extras) {
        if (isSelect(apdu)) {
            payload = null;
            // Let the person feel and see that the phones connected.
            MainActivity.buzz(this, 40);
            MainActivity a = MainActivity.current;
            if (a != null && MainActivity.visible) a.emit("ferry-touched", "{}");
            // The local server is a quick HTTP call away; answer from a worker thread.
            new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] p = arm();
                    payload = p;
                    if (p == null) {
                        sendResponseApdu(ERROR);
                        return;
                    }
                    sendResponseApdu(new byte[]{(byte) (p.length >> 8), (byte) p.length, (byte) 0x90, 0x00});
                }
            }, "ferry-tap").start();
            return null;
        }
        if (apdu.length >= 4 && apdu[0] == (byte) 0x80 && apdu[1] == (byte) 0xB0) {
            byte[] p = payload;
            if (p == null) return ERROR;
            int off = ((apdu[2] & 0xff) << 8) | (apdu[3] & 0xff);
            if (off > p.length) return ERROR;
            int n = Math.min(CHUNK, p.length - off);
            byte[] out = Arrays.copyOf(Arrays.copyOfRange(p, off, off + n), n + 2);
            out[n] = (byte) 0x90;
            out[n + 1] = 0x00;
            return out;
        }
        return NOT_FOUND;
    }

    private static boolean isSelect(byte[] a) {
        if (a.length < 5 + AID.length || a[0] != 0x00 || a[1] != (byte) 0xA4 || a[2] != 0x04) return false;
        if ((a[4] & 0xff) != AID.length) return false;
        return Arrays.equals(Arrays.copyOfRange(a, 5, 5 + AID.length), AID);
    }

    /** Asks the Ferry server on this phone for our details and a fresh tap token. */
    private static byte[] arm() {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(MainActivity.HOME + "api/tap/arm").openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(1500);
            c.setReadTimeout(1500);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            OutputStream os = c.getOutputStream();
            os.write("{}".getBytes("UTF-8"));
            os.close();
            if (c.getResponseCode() != 200) return null;
            InputStream in = c.getInputStream();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) > 0 && b.size() < 4096) b.write(buf, 0, n);
            in.close();
            return b.toByteArray();
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    @Override
    public void onDeactivated(int reason) {
        // keep the payload until the next SELECT; the reader may still be reading
    }
}
