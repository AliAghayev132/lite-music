package az.lite.music;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Kompüterdəki Lite Music ilə əlaqə (yalnız eyni Wi-Fi şəbəkəsi).
 * Kəşf: UDP 47921-ə "LITEMUSIC?" yayımı, cavab "LITEMUSIC|ad|port".
 * Cütləşmə: kompüterin Ayarlarında görünən 6 rəqəmli kod → açar (token), telefonda saxlanır.
 * Bütün çağırışlar arxa axında edilməlidir.
 */
final class Remote {

    static final int UDP_PORT = 47921;
    static final int HTTP_PORT = 47920;

    static final class Pc {
        final String name, host;
        final int port;

        Pc(String name, String host, int port) {
            this.name = name;
            this.host = host;
            this.port = port;
        }
    }

    /** HTTP xətası (kod ilə: 401 = yenidən cütləşmək lazımdır). */
    static final class HttpError extends IOException {
        final int code;

        HttpError(int code, String body) {
            super("HTTP " + code + " " + body);
            this.code = code;
        }
    }

    private final SharedPreferences prefs;
    String host, token, name;
    int port;

    Remote(Context c) {
        prefs = c.getSharedPreferences("remote", Context.MODE_PRIVATE);
        host = prefs.getString("host", null);
        port = prefs.getInt("port", HTTP_PORT);
        token = prefs.getString("token", null);
        name = prefs.getString("name", null);
    }

    boolean paired() {
        return host != null && token != null;
    }

    void save(Pc pc, String tok) {
        host = pc.host;
        port = pc.port;
        name = pc.name;
        token = tok;
        prefs.edit().putString("host", host).putInt("port", port).putString("name", name).putString("token", token).apply();
    }

    void forget() {
        token = null;
        prefs.edit().remove("token").apply();
    }

    // ------------------------------------------------------------ kəşf

    /** Şəbəkədəki kompüterləri axtarır (timeoutMs ərzində gələn cavablar). */
    static List<Pc> discover(int timeoutMs) {
        Map<String, Pc> found = new LinkedHashMap<>();
        DatagramSocket s = null;
        try {
            s = new DatagramSocket();
            s.setBroadcast(true);
            s.setSoTimeout(300);
            byte[] msg = "LITEMUSIC?".getBytes(StandardCharsets.US_ASCII);
            List<InetAddress> targets = new ArrayList<>();
            targets.add(InetAddress.getByName("255.255.255.255"));
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress a : ni.getInterfaceAddresses()) {
                    if (a.getBroadcast() != null) targets.add(a.getBroadcast());
                }
            }
            long end = System.currentTimeMillis() + timeoutMs;
            long nextSend = 0;
            byte[] buf = new byte[256];
            while (System.currentTimeMillis() < end) {
                // UDP itə bilər — bir neçə dəfə göndər
                if (System.currentTimeMillis() >= nextSend) {
                    for (InetAddress t : targets) {
                        try { s.send(new DatagramPacket(msg, msg.length, t, UDP_PORT)); } catch (IOException ignored) { }
                    }
                    nextSend = System.currentTimeMillis() + 700;
                }
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    s.receive(p);
                    String r = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                    String[] parts = r.split("\\|");
                    if (parts.length >= 3 && parts[0].equals("LITEMUSIC")) {
                        String h = p.getAddress().getHostAddress();
                        int port;
                        try { port = Integer.parseInt(parts[2].trim()); } catch (NumberFormatException e) { port = HTTP_PORT; }
                        found.put(h, new Pc(parts[1], h, port));
                    }
                } catch (SocketTimeoutException ignored) {
                }
            }
        } catch (IOException ignored) {
        } finally {
            if (s != null) s.close();
        }
        return new ArrayList<>(found.values());
    }

    // ------------------------------------------------------------ HTTP

    /** Kodla cütləş; uğurlu olsa açarı saxlayır. */
    void pair(Pc pc, String pin) throws IOException {
        String body = request(pc.host, pc.port, "POST", "/api/pair", null, "{\"pin\":\"" + pin.replaceAll("[^0-9]", "") + "\"}");
        String tok;
        try {
            tok = new org.json.JSONObject(body).optString("token", "");
        } catch (org.json.JSONException e) {
            throw new IOException(e);
        }
        if (tok.isEmpty()) throw new IOException("no token");
        save(pc, tok);
    }

    String get(String path) throws IOException {
        return request(host, port, "GET", path, token, null);
    }

    String cmd(String json) throws IOException {
        return request(host, port, "POST", "/api/cmd", token, json);
    }

    byte[] bytes(String path) throws IOException {
        HttpURLConnection c = open(host, port, "GET", path, token);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new HttpError(code, "");
            return readAll(c.getInputStream());
        } finally {
            c.disconnect();
        }
    }

    private static HttpURLConnection open(String host, int port, String method, String path, String token) throws IOException {
        URL u = new URL("http://" + host + ":" + port + path);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setConnectTimeout(2500);
        c.setReadTimeout(6000);
        c.setRequestMethod(method);
        c.setUseCaches(false);
        if (token != null) c.setRequestProperty("X-Lite-Token", token);
        return c;
    }

    private static String request(String host, int port, String method, String path, String token, String body) throws IOException {
        HttpURLConnection c = open(host, port, method, path, token);
        try {
            if (body != null) {
                byte[] b = body.getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                c.setFixedLengthStreamingMode(b.length);
                try (OutputStream o = c.getOutputStream()) { o.write(b); }
            }
            int code = c.getResponseCode();
            InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
            String text = in == null ? "" : new String(readAll(in), StandardCharsets.UTF_8);
            if (code != 200) throw new HttpError(code, text);
            return text;
        } finally {
            c.disconnect();
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }
}
