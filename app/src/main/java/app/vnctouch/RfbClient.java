package app.vnctouch;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * Schlanker VNC-Client (RFB 3.3 / 3.7 / 3.8) ohne Android-Abhängigkeiten.
 * Unterstützt VNC-Passwort-Authentifizierung und die Kodierungen
 * ZRLE, Hextile, CopyRect, Raw sowie DesktopSize.
 *
 * Der Bildspeicher {@link #fb} enthält ARGB-Pixel (0xFFRRGGBB); Zugriffe
 * darauf werden über {@link #lock} synchronisiert.
 */
public final class RfbClient {

    public interface Listener {
        void onConnected(RfbClient c, String desktopName);
        void onResize(RfbClient c, int width, int height);
        /** Bereich, der sich seit dem letzten Aufruf geändert hat. */
        void onFrame(RfbClient c, int x, int y, int w, int h);
        /** error == null, wenn die Verbindung absichtlich geschlossen wurde. */
        void onDisconnected(RfbClient c, String error);
    }

    public static final class RfbException extends IOException {
        public RfbException(String msg) { super(msg); }
    }

    // Kodierungen
    private static final int ENC_RAW = 0, ENC_COPYRECT = 1, ENC_HEXTILE = 5, ENC_ZRLE = 16, ENC_DESKTOPSIZE = -223;

    public final String host;
    public final int port;
    private final String password;
    private final Listener listener;

    public final Object lock = new Object();
    public int[] fb = new int[0];
    public int fbW, fbH;
    public String desktopName = "";

    private Socket socket;
    private DataInputStream in;
    private OutputStream out;
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private volatile boolean closed, connected, paused;
    private final AtomicBoolean started = new AtomicBoolean();

    private final Inflater inflater = new Inflater();
    private ZStream zin;
    private byte[] buf = new byte[65536];
    private final int[] tile = new int[64 * 64];

    // Zeigerbewegungen zusammenfassen, damit bei schnellen Gesten kein Rückstau entsteht
    private final Object ptrLock = new Object();
    private int ptrX, ptrY, ptrMask;
    private boolean ptrQueued;

    public RfbClient(String host, int port, String password, Listener listener) {
        this.host = host;
        this.port = port;
        this.password = password == null ? "" : password;
        this.listener = listener;
    }

    public boolean isConnected() { return connected; }
    public boolean isClosed() { return closed; }

    public void start() {
        if (!started.compareAndSet(false, true)) return;
        Thread t = new Thread(this::run, "rfb-" + host);
        t.setDaemon(true);
        t.start();
    }

    public void close() {
        closed = true;
        try { if (socket != null) socket.close(); } catch (IOException ignored) {}
        sender.shutdown();
    }

    /** Im Hintergrund keine Bildaktualisierungen mehr anfordern (Verbindung bleibt offen). */
    public void setPaused(boolean p) {
        boolean wasPaused = paused;
        paused = p;
        if (wasPaused && !p && connected) requestUpdate(false);
    }

    // ------------------------------------------------------------------ Ablauf

    private void run() {
        String error = null;
        try {
            handshake();
            loop();
        } catch (Exception e) {
            if (!closed) error = describe(e);
        } finally {
            connected = false;
            closed = true;
            try { if (socket != null) socket.close(); } catch (IOException ignored) {}
            sender.shutdownNow();
            inflater.end();
            listener.onDisconnected(this, error);
        }
    }

    private String describe(Exception e) {
        if (e instanceof RfbException) return e.getMessage();
        if (e instanceof SocketTimeoutException) return "Zeitüberschreitung – " + host + " antwortet nicht.";
        if (e instanceof ConnectException) return "Verbindung zu " + host + ":" + port + " abgelehnt. Läuft dort ein VNC-Server?";
        if (e instanceof NoRouteToHostException) return host + " ist nicht erreichbar. Ist das Handy im richtigen WLAN?";
        if (e instanceof UnknownHostException) return "Unbekannter Host: " + host;
        if (e instanceof EOFException) return "Der Server hat die Verbindung beendet.";
        String m = e.getMessage();
        return "Verbindungsfehler: " + (m != null ? m : e.getClass().getSimpleName());
    }

    private void handshake() throws IOException {
        socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 6000);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(15000);
        in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 1 << 16));
        out = new BufferedOutputStream(socket.getOutputStream(), 1 << 14);
        if (closed) throw new EOFException();

        // Protokollversion
        byte[] v = new byte[12];
        in.readFully(v);
        String vs = new String(v, StandardCharsets.US_ASCII);
        if (!vs.startsWith("RFB ")) throw new RfbException("Auf " + host + ":" + port + " läuft kein VNC-Server.");
        int major, minor;
        try {
            major = Integer.parseInt(vs.substring(4, 7));
            minor = Integer.parseInt(vs.substring(8, 11));
        } catch (NumberFormatException ex) {
            throw new RfbException("Unbekannte VNC-Protokollversion: " + vs.trim());
        }
        int ver = major > 3 ? 8 : (minor >= 8 ? 8 : (minor == 7 ? 7 : 3));
        writeNow(("RFB 003.00" + ver + "\n").getBytes(StandardCharsets.US_ASCII));

        // Sicherheitstyp
        int sec;
        if (ver == 3) {
            sec = in.readInt();
            if (sec == 0) throw new RfbException("Server lehnt ab: " + readString());
        } else {
            int n = in.readUnsignedByte();
            if (n == 0) throw new RfbException("Server lehnt ab: " + readString());
            byte[] types = new byte[n];
            in.readFully(types);
            boolean vnc = false, none = false;
            StringBuilder list = new StringBuilder();
            for (byte b : types) {
                if (b == 2) vnc = true;
                if (b == 1) none = true;
                if (list.length() > 0) list.append(", ");
                list.append(b & 0xff);
            }
            if (vnc) sec = 2;
            else if (none) sec = 1;
            else throw new RfbException("Der Server verlangt eine nicht unterstützte Anmeldeart (Typ " + list
                    + "). Bitte am VNC-Server die Anmeldung per „VNC-Passwort“ aktivieren.");
            writeNow(new byte[]{(byte) sec});
        }

        if (sec == 2) {
            byte[] challenge = new byte[16];
            in.readFully(challenge);
            writeNow(vncAuth(challenge, password));
        } else if (sec != 1) {
            throw new RfbException("Nicht unterstützte Anmeldeart (Typ " + sec + ").");
        }

        if (sec == 2 || ver == 8) {
            int result = in.readInt();
            if (result != 0) {
                String reason = ver == 8 ? readString() : "";
                throw new RfbException("Anmeldung fehlgeschlagen – Passwort falsch?"
                        + (reason.isEmpty() ? "" : "\n(" + reason + ")"));
            }
        }

        // ClientInit (geteilte Sitzung, andere Betrachter bleiben verbunden)
        writeNow(new byte[]{1});

        // ServerInit
        int w = in.readUnsignedShort();
        int h = in.readUnsignedShort();
        byte[] pf = new byte[16];
        in.readFully(pf);
        desktopName = readString();
        allocate(w, h);

        // Eigenes Pixelformat: 32 bit, Tiefe 24, Little Endian, R<<16 G<<8 B
        byte[] spf = new byte[20];
        spf[0] = 0;
        spf[4] = 32; spf[5] = 24; spf[6] = 0; spf[7] = 1;
        spf[8] = 0; spf[9] = (byte) 255;   // redMax
        spf[10] = 0; spf[11] = (byte) 255; // greenMax
        spf[12] = 0; spf[13] = (byte) 255; // blueMax
        spf[14] = 16; spf[15] = 8; spf[16] = 0;
        int[] encs = {ENC_ZRLE, ENC_HEXTILE, ENC_COPYRECT, ENC_RAW, ENC_DESKTOPSIZE};
        byte[] se = new byte[4 + 4 * encs.length];
        se[0] = 2;
        se[2] = (byte) (encs.length >> 8); se[3] = (byte) encs.length;
        for (int i = 0; i < encs.length; i++) putInt(se, 4 + 4 * i, encs[i]);
        synchronized (this) {
            out.write(spf);
            out.write(se);
            out.flush();
        }
        socket.setSoTimeout(0);
        connected = true;
        listener.onConnected(this, desktopName);
        listener.onResize(this, w, h);
        requestUpdate(false);
    }

    static byte[] vncAuth(byte[] challenge, String password) throws IOException {
        byte[] key = new byte[8];
        byte[] pw = password.getBytes(StandardCharsets.ISO_8859_1);
        for (int i = 0; i < 8; i++) {
            int b = i < pw.length ? pw[i] & 0xff : 0;
            key[i] = (byte) (Integer.reverse(b) >>> 24); // VNC kehrt die Bitreihenfolge jedes Bytes um
        }
        try {
            Cipher c = Cipher.getInstance("DES/ECB/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "DES"));
            return c.doFinal(challenge);
        } catch (Exception e) {
            throw new RfbException("DES nicht verfügbar: " + e.getMessage());
        }
    }

    private void loop() throws IOException {
        while (!closed) {
            int type = in.readUnsignedByte();
            switch (type) {
                case 0: readUpdate(); break;
                case 1: { // SetColourMapEntries (bei True Color nicht genutzt)
                    in.readUnsignedByte();
                    in.readUnsignedShort();
                    int n = in.readUnsignedShort();
                    skip(n * 6);
                    break;
                }
                case 2: break; // Bell
                case 3: { // ServerCutText
                    skip(3);
                    int len = in.readInt();
                    if (len < 0) throw new RfbException("Ungültige Zwischenablage-Nachricht.");
                    skip(len);
                    break;
                }
                default:
                    throw new RfbException("Unbekannte Nachricht vom Server (Typ " + type + ").");
            }
        }
    }

    private void readUpdate() throws IOException {
        in.readUnsignedByte();
        int n = in.readUnsignedShort();
        int dx0 = Integer.MAX_VALUE, dy0 = Integer.MAX_VALUE, dx1 = -1, dy1 = -1;
        for (int i = 0; i < n; i++) {
            int x = in.readUnsignedShort(), y = in.readUnsignedShort();
            int w = in.readUnsignedShort(), h = in.readUnsignedShort();
            int enc = in.readInt();
            if (enc == ENC_DESKTOPSIZE) {
                allocate(w, h);
                listener.onResize(this, w, h);
                dx0 = dy0 = Integer.MAX_VALUE; dx1 = dy1 = -1;
                continue;
            }
            if (x + w > fbW || y + h > fbH) throw new RfbException("Ungültiger Bildbereich vom Server.");
            switch (enc) {
                case ENC_RAW: readRaw(x, y, w, h); break;
                case ENC_COPYRECT: readCopyRect(x, y, w, h); break;
                case ENC_HEXTILE: readHextile(x, y, w, h); break;
                case ENC_ZRLE: readZrle(x, y, w, h); break;
                default: throw new RfbException("Server nutzt nicht angeforderte Kodierung " + enc + ".");
            }
            if (w > 0 && h > 0) {
                dx0 = Math.min(dx0, x); dy0 = Math.min(dy0, y);
                dx1 = Math.max(dx1, x + w); dy1 = Math.max(dy1, y + h);
            }
        }
        if (dx1 > dx0 && dy1 > dy0) listener.onFrame(this, dx0, dy0, dx1 - dx0, dy1 - dy0);
        if (!paused) requestUpdate(true);
    }

    private void allocate(int w, int h) {
        synchronized (lock) {
            fb = new int[Math.max(1, w * h)];
            fbW = w;
            fbH = h;
        }
    }

    // ------------------------------------------------------------ Kodierungen

    private void readRaw(int x, int y, int w, int h) throws IOException {
        int rowBytes = w * 4;
        // Zeilenweise in Blöcken lesen, damit große Bereiche nicht viel Speicher brauchen
        int rowsPerChunk = Math.max(1, (1 << 20) / Math.max(1, rowBytes));
        ensureBuf(Math.min(h, rowsPerChunk) * rowBytes);
        for (int r = 0; r < h; r += rowsPerChunk) {
            int rows = Math.min(rowsPerChunk, h - r);
            in.readFully(buf, 0, rows * rowBytes);
            synchronized (lock) {
                int p = 0;
                for (int j = 0; j < rows; j++) {
                    int o = (y + r + j) * fbW + x;
                    for (int i = 0; i < w; i++, p += 4) {
                        fb[o + i] = 0xFF000000 | ((buf[p + 2] & 0xff) << 16) | ((buf[p + 1] & 0xff) << 8) | (buf[p] & 0xff);
                    }
                }
            }
        }
    }

    private void readCopyRect(int x, int y, int w, int h) throws IOException {
        int sx = in.readUnsignedShort(), sy = in.readUnsignedShort();
        if (sx + w > fbW || sy + h > fbH) throw new RfbException("Ungültige CopyRect-Quelle.");
        synchronized (lock) {
            if (sy < y) {
                for (int j = h - 1; j >= 0; j--) System.arraycopy(fb, (sy + j) * fbW + sx, fb, (y + j) * fbW + x, w);
            } else {
                for (int j = 0; j < h; j++) System.arraycopy(fb, (sy + j) * fbW + sx, fb, (y + j) * fbW + x, w);
            }
        }
    }

    private int readPixel() throws IOException {
        return 0xFF000000 | (Integer.reverseBytes(in.readInt()) & 0x00FFFFFF);
    }

    private void readHextile(int x, int y, int w, int h) throws IOException {
        int bg = 0xFF000000, fg = 0xFFFFFFFF;
        for (int ty = y; ty < y + h; ty += 16) {
            int th = Math.min(16, y + h - ty);
            for (int tx = x; tx < x + w; tx += 16) {
                int tw = Math.min(16, x + w - tx);
                int sub = in.readUnsignedByte();
                if ((sub & 1) != 0) {
                    for (int i = 0; i < tw * th; i++) tile[i] = readPixel();
                } else {
                    if ((sub & 2) != 0) bg = readPixel();
                    java.util.Arrays.fill(tile, 0, tw * th, bg);
                    if ((sub & 4) != 0) fg = readPixel();
                    if ((sub & 8) != 0) {
                        int nr = in.readUnsignedByte();
                        boolean colored = (sub & 16) != 0;
                        for (int k = 0; k < nr; k++) {
                            int c = colored ? readPixel() : fg;
                            int xy = in.readUnsignedByte(), wh = in.readUnsignedByte();
                            int sx = xy >> 4, sy = xy & 15, sw = (wh >> 4) + 1, sh = (wh & 15) + 1;
                            for (int j = sy; j < Math.min(th, sy + sh); j++)
                                for (int i = sx; i < Math.min(tw, sx + sw); i++) tile[j * tw + i] = c;
                        }
                    }
                }
                putTile(tx, ty, tw, th);
            }
        }
    }

    private void readZrle(int x, int y, int w, int h) throws IOException {
        int len = in.readInt();
        if (len < 0) throw new RfbException("Ungültige ZRLE-Daten.");
        ensureBuf(len);
        in.readFully(buf, 0, len);
        inflater.setInput(buf, 0, len);
        if (zin == null) zin = new ZStream(inflater);
        ZStream z = zin;
        int[] pal = new int[128];

        for (int ty = y; ty < y + h; ty += 64) {
            int th = Math.min(64, y + h - ty);
            for (int tx = x; tx < x + w; tx += 64) {
                int tw = Math.min(64, x + w - tx);
                int n = tw * th;
                int sub = z.u8();
                if (sub == 0) {
                    for (int i = 0; i < n; i++) tile[i] = z.cpixel();
                } else if (sub == 1) {
                    java.util.Arrays.fill(tile, 0, n, z.cpixel());
                } else if (sub <= 16) {
                    for (int i = 0; i < sub; i++) pal[i] = z.cpixel();
                    int bits = sub == 2 ? 1 : (sub <= 4 ? 2 : 4);
                    int mask = (1 << bits) - 1;
                    for (int j = 0; j < th; j++) {
                        int b = 0, left = 0;
                        for (int i = 0; i < tw; i++) {
                            if (left == 0) { b = z.u8(); left = 8; }
                            left -= bits;
                            tile[j * tw + i] = pal[(b >> left) & mask];
                        }
                    }
                } else if (sub == 128) {
                    int i = 0;
                    while (i < n) {
                        int c = z.cpixel();
                        int run = z.runLength();
                        if (i + run > n) throw new RfbException("Fehlerhafte ZRLE-Daten.");
                        java.util.Arrays.fill(tile, i, i + run, c);
                        i += run;
                    }
                } else if (sub >= 130) {
                    int ps = sub - 128;
                    for (int k = 0; k < ps; k++) pal[k] = z.cpixel();
                    int i = 0;
                    while (i < n) {
                        int b = z.u8();
                        if ((b & 128) != 0) {
                            int c = pal[b & 127];
                            int run = z.runLength();
                            if (i + run > n) throw new RfbException("Fehlerhafte ZRLE-Daten.");
                            java.util.Arrays.fill(tile, i, i + run, c);
                            i += run;
                        } else {
                            tile[i++] = pal[b];
                        }
                    }
                } else {
                    throw new RfbException("Fehlerhafte ZRLE-Daten (Subtyp " + sub + ").");
                }
                putTile(tx, ty, tw, th);
            }
        }
    }

    private void putTile(int tx, int ty, int tw, int th) {
        synchronized (lock) {
            for (int j = 0; j < th; j++) System.arraycopy(tile, j * tw, fb, (ty + j) * fbW + tx, tw);
        }
    }

    /** Liest unkomprimierte Bytes aus dem (über alle Rechtecke durchgehenden) zlib-Strom. */
    private static final class ZStream {
        private final Inflater inf;
        private final byte[] b = new byte[1 << 16];
        private int pos, lim;

        ZStream(Inflater inf) { this.inf = inf; }

        int u8() throws IOException {
            if (pos == lim) fill();
            return b[pos++] & 0xff;
        }

        int cpixel() throws IOException {
            int bl = u8(), g = u8(), r = u8();
            return 0xFF000000 | (r << 16) | (g << 8) | bl;
        }

        int runLength() throws IOException {
            int run = 1, v;
            do { v = u8(); run += v; } while (v == 255);
            return run;
        }

        private void fill() throws IOException {
            try {
                int n = inf.inflate(b, 0, b.length);
                if (n == 0) throw new RfbException("ZRLE-Daten unvollständig.");
                pos = 0;
                lim = n;
            } catch (DataFormatException e) {
                throw new RfbException("ZRLE-Daten beschädigt.");
            }
        }
    }

    // ---------------------------------------------------------------- Senden

    public void requestUpdate(boolean incremental) {
        byte[] m = new byte[10];
        m[0] = 3;
        m[1] = (byte) (incremental ? 1 : 0);
        int w, h;
        synchronized (lock) { w = fbW; h = fbH; }
        m[6] = (byte) (w >> 8); m[7] = (byte) w;
        m[8] = (byte) (h >> 8); m[9] = (byte) h;
        send(m);
    }

    /** Taste senden (X11-Keysym). */
    public void key(int keysym, boolean down) {
        byte[] m = new byte[8];
        m[0] = 4;
        m[1] = (byte) (down ? 1 : 0);
        putInt(m, 4, keysym);
        send(m);
    }

    /**
     * Mauszeiger setzen. mask: Bit0 links, Bit1 Mitte, Bit2 rechts, Bit3/4 Mausrad hoch/runter.
     * Reine Bewegungen (gleiche Tasten) werden zusammengefasst.
     */
    public void pointer(int x, int y, int mask) {
        x = Math.max(0, Math.min(x, Math.max(0, fbW - 1)));
        y = Math.max(0, Math.min(y, Math.max(0, fbH - 1)));
        synchronized (ptrLock) {
            boolean buttonsChanged = mask != ptrMask;
            if (buttonsChanged && ptrQueued) {
                // Vorherige Bewegung zuerst abschicken, damit Klicks an der richtigen Stelle landen
                send(pointerMsg(ptrX, ptrY, ptrMask));
                ptrQueued = false;
            }
            ptrX = x; ptrY = y; ptrMask = mask;
            if (buttonsChanged) {
                send(pointerMsg(x, y, mask));
                return;
            }
            if (ptrQueued) return;
            ptrQueued = true;
        }
        execute(() -> {
            byte[] m;
            synchronized (ptrLock) {
                if (!ptrQueued) return;
                ptrQueued = false;
                m = pointerMsg(ptrX, ptrY, ptrMask);
            }
            writeQuiet(m);
        });
    }

    private static byte[] pointerMsg(int x, int y, int mask) {
        return new byte[]{5, (byte) mask, (byte) (x >> 8), (byte) x, (byte) (y >> 8), (byte) y};
    }

    private void send(byte[] m) { execute(() -> writeQuiet(m)); }

    private void execute(Runnable r) {
        if (closed) return;
        try { sender.execute(r); } catch (Exception ignored) { /* bereits geschlossen */ }
    }

    private void writeQuiet(byte[] m) {
        try {
            synchronized (this) {
                out.write(m);
                out.flush();
            }
        } catch (IOException ignored) {
            // Der Lese-Thread bemerkt den Abbruch und meldet ihn.
        }
    }

    private void writeNow(byte[] m) throws IOException {
        synchronized (this) {
            out.write(m);
            out.flush();
        }
    }

    // ------------------------------------------------------------ Hilfsmittel

    private String readString() throws IOException {
        int len = in.readInt();
        if (len < 0 || len > (1 << 20)) throw new RfbException("Ungültige Textlänge vom Server.");
        byte[] s = new byte[len];
        in.readFully(s);
        return new String(s, StandardCharsets.UTF_8);
    }

    private void skip(int n) throws IOException {
        while (n > 0) {
            int k = in.skipBytes(n);
            if (k <= 0) { in.readUnsignedByte(); k = 1; }
            n -= k;
        }
    }

    private void ensureBuf(int n) {
        if (buf.length < n) buf = new byte[Math.max(n, buf.length * 2)];
    }

    private static void putInt(byte[] b, int o, int v) {
        b[o] = (byte) (v >> 24); b[o + 1] = (byte) (v >> 16); b[o + 2] = (byte) (v >> 8); b[o + 3] = (byte) v;
    }
}
