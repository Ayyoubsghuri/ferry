package app.ferry;

import android.app.Activity;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.IsoDep;
import android.os.Bundle;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/**
 * The sending side of touch to send: while Send has something picked, the phone reads
 * NFC; touching another phone running Ferry returns that phone's details (JSON).
 */
final class TapReader implements NfcAdapter.ReaderCallback {
    interface Listener {
        void onTap(String json);

        void onTapError(String message);
    }

    private final Activity act;
    private final Listener listener;
    private boolean wanted;
    private boolean on;
    private long lastTap;

    TapReader(Activity act, Listener listener) {
        this.act = act;
        this.listener = listener;
    }

    static boolean supported(Activity act) {
        return NfcAdapter.getDefaultAdapter(act) != null;
    }

    static boolean enabled(Activity act) {
        NfcAdapter a = NfcAdapter.getDefaultAdapter(act);
        return a != null && a.isEnabled();
    }

    /** The page wants touch to send on (something is picked) or off. */
    void setWanted(boolean w) {
        wanted = w;
        apply(true);
    }

    /** Called from onResume / onPause: reader mode only works in the foreground. */
    void apply(boolean foreground) {
        NfcAdapter a = NfcAdapter.getDefaultAdapter(act);
        if (a == null) return;
        boolean should = wanted && foreground;
        try {
            if (should && !on) {
                Bundle opts = new Bundle();
                opts.putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 1000);
                a.enableReaderMode(act, this,
                        NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_NFC_B | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK,
                        opts);
                on = true;
            } else if (!should && on) {
                a.disableReaderMode(act);
                on = false;
            }
        } catch (Exception ignored) {
            // the activity may be finishing
        }
    }

    @Override
    public void onTagDiscovered(Tag tag) {
        IsoDep iso = IsoDep.get(tag);
        if (iso == null) return; // a card or sticker, not a phone
        long now = System.currentTimeMillis();
        if (now - lastTap < 2500) return; // still touching from the last read
        try {
            iso.connect();
            iso.setTimeout(4000);
            byte[] aid = TapService.AID;
            byte[] select = new byte[6 + aid.length];
            select[0] = 0x00;
            select[1] = (byte) 0xA4;
            select[2] = 0x04;
            select[3] = 0x00;
            select[4] = (byte) aid.length;
            System.arraycopy(aid, 0, select, 5, aid.length);
            select[select.length - 1] = 0x00;
            byte[] r = iso.transceive(select);
            if (!ok(r) || r.length != 4) {
                if (r.length >= 2 && r[r.length - 2] == 0x6A) return; // not a phone running Ferry
                listener.onTapError("The other phone didn't answer. Open Ferry on it once and try again.");
                return;
            }
            int len = ((r[0] & 0xff) << 8) | (r[1] & 0xff);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            while (out.size() < len) {
                int off = out.size();
                byte[] c = iso.transceive(new byte[]{(byte) 0x80, (byte) 0xB0, (byte) (off >> 8), (byte) off, 0x00});
                if (!ok(c) || c.length <= 2) throw new Exception("read failed");
                out.write(c, 0, c.length - 2);
            }
            lastTap = now;
            listener.onTap(new String(Arrays.copyOf(out.toByteArray(), len), "UTF-8"));
        } catch (Exception e) {
            listener.onTapError("Hold the phones together a little longer");
        } finally {
            try {
                iso.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static boolean ok(byte[] r) {
        return r != null && r.length >= 2 && r[r.length - 2] == (byte) 0x90 && r[r.length - 1] == 0x00;
    }
}
