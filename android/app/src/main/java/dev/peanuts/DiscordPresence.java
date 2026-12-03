package dev.peanuts;
import android.content.Context;
import android.util.*;
import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import javax.net.ssl.SSLSocketFactory;
import org.json.*;

public final class DiscordPresence {
    private static final String TAG = "peanuts.rpc";
    private static final String HOST = "gateway.discord.gg";
    private static final String PATH = "/?v=10&encoding=json";
    private static volatile Thread runner;
    private static volatile boolean active;
    private static volatile Socket sockRef;
    private static volatile String curGame;
    private static volatile long tStart;

    public static synchronized void start(
            Context c, String game) {
        if (!PeanutsPrefs.discordRpc(c)) {
            stop(); return;
        }
        String tok = PeanutsPrefs.discordToken(c).trim();
        if (tok.isEmpty()) return;
        String g = (game == null || game.trim().isEmpty())
            ? "Nintendo Switch" : game.trim();
        if (active && g.equals(curGame)
            && runner != null && runner.isAlive()) return;
        stop();
        curGame = g;
        tStart = System.currentTimeMillis();
        active = true;
        Thread t = new Thread(
            () -> loop(tok, g, tStart), "discord-rpc");
        t.setDaemon(true);
        runner = t;
        t.start();
    }

    public static synchronized void stop() {
        active = false;
        curGame = null;
        Socket s = sockRef;
        sockRef = null;
        if (s != null) {
            try { s.close(); } catch (Exception e) {}
        }
        Thread t = runner;
        runner = null;
        if (t != null) t.interrupt();
    }

    private static void loop(
            String tok, String game, long t0) {
        while (active) {
            Socket s = null;
            Thread hb = null;
            try {
                s = SSLSocketFactory.getDefault()
                    .createSocket(HOST, 443);
                s.setSoTimeout(60000);
                sockRef = s;
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                hs(in, out);
                final OutputStream ws = out;
                final int[] seq = new int[]{-1};
                final Object lk = new Object();
                String raw = read(in);
                if (raw == null) throw new EOFException();
                long iv = new JSONObject(raw)
                    .getJSONObject("d")
                    .getLong("heartbeat_interval");
                hb = new Thread(() -> {
                    try {
                        Thread.sleep(Math.min(iv / 2, 5000));
                        while (active) {
                            JSONObject m = new JSONObject();
                            m.put("op", 1);
                            m.put("d", seq[0] >= 0
                                ? seq[0] : JSONObject.NULL);
                            synchronized (lk) {
                                send(ws, m.toString());
                            }
                            Thread.sleep(iv);
                        }
                    } catch (Exception e) {}
                }, "discord-hb");
                hb.setDaemon(true);
                hb.start();
                JSONObject pr = new JSONObject();
                pr.put("os", "Android");
                pr.put("browser", "Peanuts Native");
                pr.put("device", "Peanuts Native");
                JSONObject act = new JSONObject();
                act.put("name", game);
                act.put("type", 0);
                act.put("details", "Peanuts Native");
                act.put("timestamps",
                    new JSONObject().put("start", t0));
                JSONObject ps = new JSONObject();
                ps.put("since", t0);
                ps.put("activities",
                    new JSONArray().put(act));
                ps.put("status", "online");
                ps.put("afk", false);
                JSONObject d = new JSONObject();
                d.put("token", tok);
                d.put("intents", 0);
                d.put("properties", pr);
                d.put("presence", ps);
                JSONObject id = new JSONObject();
                id.put("op", 2);
                id.put("d", d);
                synchronized (lk) {
                    send(ws, id.toString());
                }
                Log.i(TAG, "RPC active: " + game);
                while (active) {
                    String msg = read(in);
                    if (msg == null) break;
                    JSONObject p = new JSONObject(msg);
                    if (!p.isNull("s"))
                        seq[0] = p.getInt("s");
                    int op = p.optInt("op", -1);
                    if (op == 1) {
                        JSONObject pg = new JSONObject();
                        pg.put("op", 1);
                        pg.put("d", seq[0] >= 0
                            ? seq[0] : JSONObject.NULL);
                        synchronized (lk) {
                            send(ws, pg.toString());
                        }
                    } else if (op == 7 || op == 9) break;
                }
            } catch (Exception e) {
                if (active) Log.w(TAG, "RPC err: " + e);
            } finally {
                if (hb != null) hb.interrupt();
                if (s != null) {
                    try { s.close(); } catch (Exception e) {}
                }
                if (sockRef == s) sockRef = null;
            }
            if (active) {
                try { Thread.sleep(5000); }
                catch (Exception e) { break; }
            }
        }
    }

    private static void hs(InputStream in,
            OutputStream out) throws IOException {
        byte[] n = new byte[16];
        new SecureRandom().nextBytes(n);
        String k = Base64.encodeToString(
            n, Base64.NO_WRAP);
        String r = "GET " + PATH + " HTTP/1.1
"
            + "Host: " + HOST + "
"
            + "Upgrade: websocket
"
            + "Connection: Upgrade
"
            + "Sec-WebSocket-Key: " + k + "
"
            + "Sec-WebSocket-Version: 13

";
        out.write(r.getBytes(StandardCharsets.UTF_8));
        out.flush();
        ByteArrayOutputStream h =
            new ByteArrayOutputStream();
        int a = 0, b = 0, c = 0, x;
        while ((x = in.read()) != -1) {
            h.write(x);
            if (a == 13 && b == 10
                && c == 13 && x == 10) break;
            a = b; b = c; c = x;
        }
        if (!h.toString("UTF-8").contains("101"))
            throw new IOException("WS upgrade failed");
    }

    private static void send(OutputStream out,
            String txt) throws IOException {
        byte[] p = txt.getBytes(StandardCharsets.UTF_8);
        byte[] m = new byte[4];
        new SecureRandom().nextBytes(m);
        ByteArrayOutputStream f =
            new ByteArrayOutputStream();
        f.write(0x81);
        int len = p.length;
        if (len <= 125) f.write(0x80 | len);
        else if (len <= 65535) {
            f.write(0x80 | 126);
            f.write((len >> 8) & 0xFF);
            f.write(len & 0xFF);
        } else {
            f.write(0x80 | 127);
            for (int i = 7; i >= 0; i--)
                f.write((int)(((long)len >> (8*i)) & 0xFF));
        }
        f.write(m);
        for (int i = 0; i < len; i++)
            f.write(p[i] ^ m[i & 3]);
        out.write(f.toByteArray());
        out.flush();
    }

    private static String read(InputStream in)
            throws IOException {
        while (true) {
            int b0 = in.read();
            if (b0 == -1) return null;
            int op = b0 & 0x0F;
            int b1 = in.read();
            if (b1 == -1) return null;
            boolean msk = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126)
                len = ((in.read() & 0xFF) << 8)
                    | (in.read() & 0xFF);
            else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++)
                    len = (len << 8) | (in.read() & 0xFF);
            }
            byte[] m = new byte[4];
            if (msk) full(in, m);
            byte[] d = new byte[(int) len];
            full(in, d);
            if (msk)
                for (int i = 0; i < d.length; i++)
                    d[i] ^= m[i & 3];
            if (op == 8) return null;
            if (op == 1)
                return new String(
                    d, StandardCharsets.UTF_8);
        }
    }

    private static void full(InputStream in,
            byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) throw new EOFException();
            off += n;
        }
    }
}
