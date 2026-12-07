package dev.peanuts;
import android.content.Context;
import android.util.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;
import javax.net.ssl.*;
import org.json.*;

public final class DiscordPresence {
    private static final String TAG = "peanuts.rpc";
    private static final String HOST = "gateway.discord.gg";
    private static final String PATH = "/?v=10&encoding=json";
    private static final String APP = "1578129113539944499";
    private static final String FALLBACK_ASSET = "1578406087852294205";
    private static final Map<String, String> ASSETS = new HashMap<>();
    static {
        ASSETS.put("010003f003a34000", "1578404920212721784");
        ASSETS.put("01001f5010dfa000", "1578404921714147480");
        ASSETS.put("0100453019aa8000", "1578404921307566333");
        ASSETS.put("0100535012974000", "1578404918732128317");
        ASSETS.put("01005ca01580e000", "1578404921814941707");
        ASSETS.put("01006f8002326000", "1578404921546637434");
        ASSETS.put("01007ef00011e000", "1578404921085132881");
        ASSETS.put("010085500130a000", "1578404920703586324");
        ASSETS.put("0100a00019de0000", "1578404918971080768");
        ASSETS.put("0100f7e00c70e000", "1578404920133165056");
    }
    private static volatile Thread runner;
    private static volatile boolean active;
    private static volatile Socket sockRef;
    private static volatile Object lockRef;
    private static volatile String curId;
    private static volatile long tStart;

    private static java.io.File flagFile(Context c) {
        return new java.io.File(c.getApplicationContext().getFilesDir(), "peanuts_rpc_active");
    }
    private static void setFlag(Context c, boolean on) {
        try {
            java.io.File f = flagFile(c);
            if (on) f.createNewFile(); else if (f.exists()) f.delete();
        } catch (Exception ignored) {}
    }

    public static void clearOnce(Context c) {
        if (flagFile(c).exists() || !PeanutsPrefs.discordRpc(c)) return;
        final String tok = PeanutsPrefs.discordToken(c).trim();
        if (tok.isEmpty()) return;
        Thread t = new Thread(() -> {
            Socket s = null;
            try {
                s = SSLSocketFactory.getDefault().createSocket(HOST, 443);
                s.setSoTimeout(8000);
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                hs(in, out);
                if (read(in) == null) return;
                JSONObject clearAct = new JSONObject()
                    .put("since", JSONObject.NULL)
                    .put("activities", new JSONArray())
                    .put("status", "online")
                    .put("afk", false);
                JSONObject pr = new JSONObject()
                    .put("os", "Android")
                    .put("browser", "Discord Android")
                    .put("device", "Peanuts Native");
                JSONObject id = new JSONObject().put("op", 2).put("d", new JSONObject()
                    .put("token", tok)
                    .put("capabilities", 16381)
                    .put("properties", pr)
                    .put("presence", clearAct));
                send(out, id.toString());
                out.flush();
                Thread.sleep(250);
                send(out, new JSONObject().put("op", 3).put("d", clearAct).toString());
                out.flush();
                Thread.sleep(150);
                byte[] m = new byte[4];
                new SecureRandom().nextBytes(m);
                out.write(new byte[]{(byte) 0x88, (byte) 0x80, m[0], m[1], m[2], m[3]});
                out.flush();
            } catch (Exception ignored) {
            } finally {
                if (s != null) { try { s.close(); } catch (Exception ignored) {} }
            }
        }, "discord-clear-once");
        t.setDaemon(true);
        t.start();
    }

    public static synchronized void start(Context c, String tid, String game) { start(c, tid, game, null); }

    public static synchronized void start(Context c, String tid, String game, String driver) {
        if (!PeanutsPrefs.discordRpc(c)) { stop(c); return; }
        String tok = PeanutsPrefs.discordToken(c).trim();
        if (tok.isEmpty()) return;
        String id = tid == null ? "" : tid.trim().toLowerCase();
        String g = (game == null || game.trim().isEmpty()) ? "Nintendo Switch" : game.trim();
        String playLabel = "First session";
        String shortHours = "";
        try {
            dev.peanuts.launch.PlayLedger.Entry pe = dev.peanuts.launch.PlayTime.of(c, tid);
            long mins = (pe != null ? pe.ms : 0L) / 60000L;
            if (mins >= 60L) {
                String hrs = String.format(java.util.Locale.US, "%.1f", mins / 60.0);
                playLabel = hrs + " hrs played";
                shortHours = " (" + hrs + "h)";
            } else if (mins > 0L) {
                playLabel = mins + " min played";
                shortHours = " (" + mins + "m)";
            }
        } catch (Throwable ignored) {}
        final String detailsText = playLabel + " · via Peanuts Native";
        final String stateText = ((driver == null || driver.trim().isEmpty()) ? "System GPU" : driver.trim()) + " · Android";
        final String largeText = g + shortHours;
        String key = id + ":" + g + ":" + stateText;
        if (active && key.equals(curId) && runner != null && runner.isAlive()) return;
        stop(c);
        setFlag(c, true);
        curId = key;
        tStart = System.currentTimeMillis();
        active = true;
        Thread t = new Thread(() -> loop(tok, id, g, detailsText, stateText, largeText, tStart), "discord-rpc");
        t.setDaemon(true);
        runner = t;
        t.start();
    }

    public static synchronized void stop(Context c) {
        if (c != null) setFlag(c, false);
        stop();
    }

    public static synchronized void stop() {
        active = false;
        curId = null;
        final Socket s = sockRef;
        final Object lk = lockRef;
        sockRef = null;
        lockRef = null;
        if (s != null) {
            Thread closer = new Thread(() -> {
                try {
                    String clear = new JSONObject().put("op", 3).put("d", new JSONObject()
                        .put("since", JSONObject.NULL)
                        .put("activities", new JSONArray())
                        .put("status", "online")
                        .put("afk", false)).toString();
                    byte[] m = new byte[4];
                    new SecureRandom().nextBytes(m);
                    byte[] closeFrame = new byte[]{(byte) 0x88, (byte) 0x80, m[0], m[1], m[2], m[3]};
                    OutputStream out = s.getOutputStream();
                    if (lk != null) {
                        synchronized (lk) {
                            send(out, clear);
                            out.flush();
                            Thread.sleep(150);
                            out.write(closeFrame);
                            out.flush();
                        }
                    } else {
                        send(out, clear);
                        out.flush();
                        Thread.sleep(150);
                        out.write(closeFrame);
                        out.flush();
                    }
                } catch (Exception ignored) {
                } finally {
                    try { s.close(); } catch (Exception ignored) {}
                }
            }, "discord-close");
            closer.setDaemon(true);
            closer.start();
            try { closer.join(300); } catch (InterruptedException ignored) {}
        }
        Thread t = runner;
        runner = null;
        if (t != null) t.interrupt();
    }

    private static String resolveAsset(String tok, String tidLower) {
        if (tidLower.length() != 16) return FALLBACK_ASSET;
        String cached = ASSETS.get(tidLower);
        if (cached != null) return cached;
        try {
            String api = "https://discord.com" + APP + "/assets";
            HttpsURLConnection c = (HttpsURLConnection) new URL(api).openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.setRequestProperty("Authorization", tok);
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (c.getResponseCode() == 200) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                try (InputStream i = c.getInputStream()) {
                    byte[] buf = new byte[1024]; int n;
                    while ((n = i.read(buf)) > 0) b.write(buf, 0, n);
                }
                JSONArray arr = new JSONArray(b.toString("UTF-8"));
                for (int k = 0; k < arr.length(); k++) {
                    JSONObject o = arr.getJSONObject(k);
                    String name = o.optString("name", "").toLowerCase();
                    String id = o.optString("id", "");
                    if (name.length() == 16 && !id.isEmpty()) {
                        ASSETS.put(name, id);
                    }
                }
                String resolved = ASSETS.get(tidLower);
                if (resolved != null) return resolved;
            }
        } catch (Exception e) {
            Log.w(TAG, "resolveAsset err: " + e.getMessage());
        }
        return FALLBACK_ASSET;
    }

    private static JSONObject buildPresence(String assetKey, String game, String detailsText, String stateText, String largeText, long t0) throws JSONException {
        JSONObject act = new JSONObject()
            .put("name", game)
            .put("type", 0)
            .put("application_id", APP)
            .put("details", detailsText)
            .put("state", stateText)
            .put("timestamps", new JSONObject().put("start", t0))
            .put("assets", new JSONObject()
                .put("large_image", assetKey)
                .put("large_text", largeText));
        return new JSONObject()
            .put("since", t0)
            .put("activities", new JSONArray().put(act))
            .put("status", "online")
            .put("afk", false);
    }

    private static void loop(String tok, String tidLower, String game, String detailsText, String stateText, String largeText, long t0) {
        String assetKey = resolveAsset(tok, tidLower);
        while (active) {
            Socket s = null; Thread hb = null;
            try {
                s = SSLSocketFactory.getDefault().createSocket(HOST, 443);
                s.setSoTimeout(60000); sockRef = s;
                InputStream in = s.getInputStream(); OutputStream out = s.getOutputStream();
                hs(in, out);
                final OutputStream ws = out; final int[] seq = {-1}; final Object lk = new Object();
                lockRef = lk;
                String raw = read(in);
                if (raw == null) throw new EOFException("EOF waiting for HELLO");
                long iv = new JSONObject(raw).getJSONObject("d").getLong("heartbeat_interval");
                s.setSoTimeout((int) Math.min(iv + 15000L, Integer.MAX_VALUE));
                hb = new Thread(() -> {
                    try {
                        Thread.sleep(Math.min(iv / 2, 5000));
                        while (active) {
                            JSONObject m = new JSONObject().put("op", 1)
                                .put("d", seq[0] >= 0 ? seq[0] : JSONObject.NULL);
                            synchronized (lk) { send(ws, m.toString()); }
                            Thread.sleep(iv);
                        }
                    } catch (Exception e) {}
                }, "discord-hb");
                hb.setDaemon(true); hb.start();

                JSONObject pr = new JSONObject()
                    .put("os", "Android")
                    .put("browser", "Discord Android")
                    .put("device", "Peanuts Native");
                JSONObject id = new JSONObject().put("op", 2).put("d", new JSONObject()
                    .put("token", tok)
                    .put("capabilities", 16381)
                    .put("properties", pr)
                    .put("presence", buildPresence(assetKey, game, detailsText, stateText, largeText, t0)));
                synchronized (lk) { send(ws, id.toString()); }

                while (active) {
                    String msg = read(in);
                    if (msg == null) break;
                    JSONObject p = new JSONObject(msg);
                    if (!p.isNull("s")) seq[0] = p.getInt("s");
                    int op = p.optInt("op", -1);
                    String ev = p.optString("t", "");
                    if (op == 0 && "READY".equals(ev)) {
                        JSONObject pu = new JSONObject().put("op", 3).put("d", buildPresence(assetKey, game, detailsText, stateText, largeText, t0));
                        synchronized (lk) { send(ws, pu.toString()); }
                    } else if (op == 1) {
                        JSONObject pg = new JSONObject().put("op", 1)
                            .put("d", seq[0] >= 0 ? seq[0] : JSONObject.NULL);
                        synchronized (lk) { send(ws, pg.toString()); }
                    } else if (op == 7 || op == 9) break;
                }
            } catch (Exception e) {
                if (active) Log.w(TAG, "RPC error: " + e.getMessage());
            } finally {
                if (hb != null) hb.interrupt();
                if (s != null) { try { s.close(); } catch (Exception e) {} }
                if (sockRef == s) { sockRef = null; lockRef = null; }
            }
            if (active) { try { Thread.sleep(5000); } catch (Exception e) { break; } }
        }
    }

    private static void hs(InputStream in, OutputStream out) throws IOException {
        byte[] n = new byte[16]; new SecureRandom().nextBytes(n);
        String k = android.util.Base64.encodeToString(n, android.util.Base64.NO_WRAP);
        String r = "GET " + PATH + " HTTP/1.1\r\n"
            + "Host: " + HOST + "\r\n"
            + "Upgrade: websocket\r\n"
            + "Connection: Upgrade\r\n"
            + "Sec-WebSocket-Key: " + k + "\r\n"
            + "Sec-WebSocket-Version: 13\r\n\r\n";
        out.write(r.getBytes(StandardCharsets.UTF_8)); out.flush();
        ByteArrayOutputStream h = new ByteArrayOutputStream();
        int a = 0, b = 0, c = 0, x;
        while ((x = in.read()) != -1) {
            h.write(x);
            if (a == 13 && b == 10 && c == 13 && x == 10) break;
            a = b; b = c; c = x;
        }
        String status = h.toString("UTF-8").split("\r\n")[0];
        if (!status.contains("101")) throw new IOException("WS upgrade failed: " + status);
    }

    private static void send(OutputStream out, String txt) throws IOException {
        byte[] p = txt.getBytes(StandardCharsets.UTF_8);
        byte[] m = new byte[4]; new SecureRandom().nextBytes(m);
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write(0x81);
        int len = p.length;
        if (len <= 125) f.write(0x80 | len);
        else if (len <= 65535) { f.write(0x80 | 126); f.write((len >> 8) & 0xFF); f.write(len & 0xFF); }
        else {
            f.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) f.write((int)(((long)len >> (8*i)) & 0xFF));
        }
        f.write(m);
        for (int i = 0; i < len; i++) f.write(p[i] ^ m[i & 3]);
        out.write(f.toByteArray()); out.flush();
    }

    private static String read(InputStream in) throws IOException {
        while (true) {
            int b0 = in.read(); if (b0 == -1) return null;
            int op = b0 & 0x0F, b1 = in.read(); if (b1 == -1) return null;
            boolean msk = (b1 & 0x80) != 0; long len = b1 & 0x7F;
            if (len == 126) len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
            else if (len == 127) { len = 0; for (int i = 0; i < 8; i++) len = (len << 8) | (in.read() & 0xFF); }
            byte[] m = new byte[4]; if (msk) full(in, m);
            byte[] d = new byte[(int) len]; full(in, d);
            if (msk) for (int i = 0; i < d.length; i++) d[i] ^= m[i & 3];
            if (op == 8) return null;
            if (op == 1) return new String(d, StandardCharsets.UTF_8);
        }
    }

    private static void full(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) throw new EOFException();
            off += n;
        }
    }
}
