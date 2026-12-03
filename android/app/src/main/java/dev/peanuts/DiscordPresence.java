package dev.peanuts;
import android.content.Context;
import android.util.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import javax.net.ssl.*;
import org.json.*;

public final class DiscordPresence {
    private static final String TAG = "peanuts.rpc";
    private static final String HOST = "gateway.discord.gg";
    private static final String PATH = "/?v=10&encoding=json";
    private static final String APP = "1576129113539944499";
    private static volatile Thread runner;
    private static volatile boolean active;
    private static volatile Socket sockRef;
    private static volatile String curId;
    private static volatile long tStart;

    public static synchronized void start(Context c, String tid, String game) {
        if (!PeanutsPrefs.discordRpc(c)) { stop(); return; }
        String tok = PeanutsPrefs.discordToken(c).trim();
        if (tok.isEmpty()) return;
        String id = tid == null ? "" : tid.trim().toUpperCase();
        String g = (game == null || game.trim().isEmpty()) ? "Switch" : game.trim();
        String key = id + ":" + g;
        if (active && key.equals(curId) && runner != null && runner.isAlive()) return;
        stop();
        curId = key;
        tStart = System.currentTimeMillis();
        active = true;
        Thread t = new Thread(() -> loop(tok, id, g, tStart), "discord-rpc");
        t.setDaemon(true);
        runner = t;
        t.start();
    }

    public static synchronized void stop() {
        active = false;
        curId = null;
        Socket s = sockRef;
        sockRef = null;
        if (s != null) { try { s.close(); } catch (Exception e) {} }
        Thread t = runner;
        runner = null;
        if (t != null) t.interrupt();
    }

    private static String findCoverUrl(String game) {
        try {
            String clean = game.replace("®", "").replace("™", "").replace("–", "-").trim();
            String q = URLEncoder.encode(clean, "UTF-8");
            String api = "https://nintendo-europe.com" + q
                + "&fq=type:GAME%20AND%20system_type:nintendoswitch*&rows=1&wt=json";
            HttpsURLConnection c = (HttpsURLConnection) new URL(api).openConnection();
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            if (c.getResponseCode() != 200) return null;
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            try (InputStream i = c.getInputStream()) {
                byte[] buf = new byte[1024]; int n;
                while ((n = i.read(buf)) > 0) b.write(buf, 0, n);
            }
            JSONArray docs = new JSONObject(b.toString("UTF-8"))
                .getJSONObject("response").optJSONArray("docs");
            if (docs == null || docs.length() == 0) return null;
            JSONObject doc = docs.getJSONObject(0);
            String img = doc.optString("image_url_sq_s", doc.optString("image_url", ""));
            if (img.isEmpty()) return null;
            return img.startsWith("//") ? "https:" + img : img;
        } catch (Exception e) {
            Log.w(TAG, "findCoverUrl failed: " + e.getMessage());
            return null;
        }
    }

    private static String fetchDefaultAsset(String tok) {
        try {
            String api = "https://discord.com" + APP + "/assets";
            HttpsURLConnection c = (HttpsURLConnection) new URL(api).openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.setRequestProperty("Authorization", tok);
            if (c.getResponseCode() != 200) return "peanuts";
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            try (InputStream i = c.getInputStream()) {
                byte[] buf = new byte[1024]; int n;
                while ((n = i.read(buf)) > 0) b.write(buf, 0, n);
            }
            JSONArray arr = new JSONArray(b.toString("UTF-8"));
            for (int k = 0; k < arr.length(); k++) {
                JSONObject o = arr.getJSONObject(k);
                if ("peanuts".equals(o.optString("name"))) {
                    String id = o.optString("id", "");
                    if (!id.isEmpty()) return id;
                }
            }
        } catch (Exception ignored) {}
        return "peanuts";
    }

    private static String fetchAsset(String tok, String game) {
        try {
            String img = findCoverUrl(game);
            if (img == null) return null;
            String api = "https://discord.com" + APP + "/external-assets";
            HttpsURLConnection c = (HttpsURLConnection) new URL(api).openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.setDoOutput(true);
            c.setRequestProperty("Authorization", tok);
            c.setRequestProperty("Content-Type", "application/json");
            byte[] body = new JSONObject().put("urls", new JSONArray().put(img))
                .toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream o = c.getOutputStream()) { o.write(body); }
            int code = c.getResponseCode();
            if (code != 200) { Log.w(TAG, "external-assets HTTP " + code); return null; }
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            try (InputStream i = c.getInputStream()) {
                byte[] buf = new byte[1024]; int n;
                while ((n = i.read(buf)) > 0) b.write(buf, 0, n);
            }
            JSONArray arr = new JSONArray(b.toString("UTF-8"));
            if (arr.length() == 0) return null;
            String ext = arr.getJSONObject(0).optString("external_asset_path", "");
            return ext.isEmpty() ? null : (ext.startsWith("mp:") ? ext : "mp:" + ext);
        } catch (Exception e) {
            Log.w(TAG, "fetchAsset failed: " + e.getMessage());
            return null;
        }
    }

    private static JSONObject buildPresence(String game, long t0, String asset) throws JSONException {
        JSONObject act = new JSONObject().put("name", game).put("type", 0)
            .put("application_id", APP).put("details", "via Peanuts Native").put("state", "Android")
            .put("timestamps", new JSONObject().put("start", t0));
        act.put("assets", new JSONObject().put("large_image", asset != null ? asset : "peanuts").put("large_text", game));
        return new JSONObject().put("since", t0).put("activities", new JSONArray().put(act))
            .put("status", "online").put("afk", false);
    }

    private static void loop(String tok, String tid, String game, long t0) {
        while (active) {
            Socket s = null; Thread hb = null;
            try {
                s = SSLSocketFactory.getDefault().createSocket(HOST, 443);
                s.setSoTimeout(60000); sockRef = s;
                InputStream in = s.getInputStream(); OutputStream out = s.getOutputStream();
                hs(in, out);
                final OutputStream ws = out; final int[] seq = {-1}; final Object lk = new Object();
                String defAsset = fetchDefaultAsset(tok);
                String raw = read(in);
                if (raw == null) throw new EOFException("EOF waiting for HELLO");
                long iv = new JSONObject(raw).getJSONObject("d").getLong("heartbeat_interval");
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
                    .put("presence", buildPresence(game, t0, defAsset)));
                synchronized (lk) { send(ws, id.toString()); }

                while (active) {
                    String msg = read(in);
                    if (msg == null) break;
                    JSONObject p = new JSONObject(msg);
                    if (!p.isNull("s")) seq[0] = p.getInt("s");
                    int op = p.optInt("op", -1);
                    String ev = p.optString("t", "");
                    if (op == 0 && "READY".equals(ev)) {
                        JSONObject pu = new JSONObject().put("op", 3).put("d", buildPresence(game, t0, defAsset));
                        synchronized (lk) { send(ws, pu.toString()); }
                        new Thread(() -> {
                            String asset = fetchAsset(tok, game);
                            if (asset != null && active) {
                                try {
                                    JSONObject pu2 = new JSONObject().put("op", 3).put("d", buildPresence(game, t0, asset));
                                    synchronized (lk) { send(ws, pu2.toString()); }
                                } catch (Exception ignored) {}
                            }
                        }, "discord-cover").start();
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
                if (sockRef == s) sockRef = null;
            }
            if (active) { try { Thread.sleep(5000); } catch (Exception e) { break; } }
        }
    }

    private static void hs(InputStream in, OutputStream out) throws IOException {
        byte[] n = new byte[16]; new SecureRandom().nextBytes(n);
        String k = Base64.encodeToString(n, Base64.NO_WRAP);
        String eol = "\r\n";
        String r = "GET " + PATH + " HTTP/1.1" + eol
            + "Host: " + HOST + eol
            + "Upgrade: websocket" + eol
            + "Connection: Upgrade" + eol
            + "Sec-WebSocket-Key: " + k + eol
            + "Sec-WebSocket-Version: 13" + eol + eol;
        out.write(r.getBytes(StandardCharsets.UTF_8)); out.flush();
        ByteArrayOutputStream h = new ByteArrayOutputStream();
        int a = 0, b = 0, c = 0, x;
        while ((x = in.read()) != -1) {
            h.write(x);
            if (a == 13 && b == 10 && c == 13 && x == 10) break;
            a = b; b = c; c = x;
        }
        if (!h.toString("UTF-8").contains("101")) throw new IOException("WS fail");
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
