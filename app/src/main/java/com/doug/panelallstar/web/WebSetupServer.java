package com.doug.panelallstar.web;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * A deliberately tiny HTTP/1.0 server for editing the connection settings from a browser on the LAN.
 * It runs only while the radio's Web setup screen is open and every request needs the PIN shown on that
 * screen. The password is write-only: it is never sent back to the browser.
 *
 * Pure Java (no Android classes) so it can be tested on the JVM.
 */
public final class WebSetupServer {

    /** Settings storage, implemented over SharedPreferences on the radio. */
    public interface Store {
        String get(String key);
        void put(String key, String value);
    }

    public interface Events {
        /** Settings were saved from the browser. Called on the server thread. */
        void onSaved();
        /** The server stopped (closed, timed out, or too many wrong PINs). */
        void onStopped(String why);
    }

    public static final String HOST = "host";
    public static final String PORT = "port";
    public static final String USER = "user";
    public static final String PASS = "pass";
    public static final String DIAL = "dial";

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int MAX_REQUEST = 8192;
    private static final int MAX_BAD_PINS = 5;
    private static final int SOCKET_TIMEOUT_MS = 10000;

    private final Store store;
    private final Events events;
    private final String pin;
    private final long lifetimeMs;
    private ServerSocket server;
    private Thread thread;
    private volatile boolean running;
    private volatile String stopReason = "closed";
    private int badPins;

    public WebSetupServer(Store store, Events events, long lifetimeMs) {
        this.store = store;
        this.events = events;
        this.lifetimeMs = lifetimeMs;
        SecureRandom r = new SecureRandom();
        this.pin = String.format(Locale.US, "%06d", r.nextInt(1000000));
    }

    public String pin() { return pin; }

    public int port() { return server == null ? -1 : server.getLocalPort(); }

    /** Binds to all interfaces. Port 0 picks a free port (tests). */
    public void start(int port) throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(port));
        server.setSoTimeout(1000);
        running = true;
        final long deadline = System.currentTimeMillis() + lifetimeMs;
        thread = new Thread(new Runnable() {
            @Override public void run() {
                while (running) {
                    if (System.currentTimeMillis() > deadline) { stopReason = "timed out"; break; }
                    Socket s;
                    try {
                        s = server.accept();
                    } catch (java.net.SocketTimeoutException e) {
                        continue;
                    } catch (IOException e) {
                        break;
                    }
                    try {
                        s.setSoTimeout(SOCKET_TIMEOUT_MS);
                        handle(s);
                    } catch (IOException ignored) {
                    } finally {
                        try { s.close(); } catch (IOException ignored) {}
                    }
                }
                running = false;
                try { server.close(); } catch (IOException ignored) {}
                events.onStopped(stopReason);
            }
        }, "web-setup");
        thread.start();
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) {}
    }

    public boolean isRunning() { return running; }

    // ------------------------------------------------------------------ HTTP

    private void handle(Socket s) throws IOException {
        InputStream in = s.getInputStream();
        OutputStream out = s.getOutputStream();
        byte[] head = readHead(in);
        if (head == null) { send(out, 400, "Bad request", page("Bad request", "<p>Bad request.</p>")); return; }
        String headStr = new String(head, UTF8);
        String[] lines = headStr.split("\r\n");
        String[] req = lines[0].split(" ");
        if (req.length < 2) { send(out, 400, "Bad request", page("Bad request", "<p>Bad request.</p>")); return; }
        String method = req[0];
        String path = req[1];
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int contentLength = 0;
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c > 0 && lines[i].substring(0, c).trim().equalsIgnoreCase("content-length")) {
                try { contentLength = Integer.parseInt(lines[i].substring(c + 1).trim()); } catch (NumberFormatException e) { contentLength = -1; }
            }
        }
        if (!"/".equals(path)) { send(out, 404, "Not found", page("Not found", "<p>Not found. <a href=\"/\">Setup</a></p>")); return; }
        if ("GET".equals(method)) { send(out, 200, "OK", loginPage(null)); return; }
        if (!"POST".equals(method)) { send(out, 405, "Method not allowed", page("Error", "<p>Method not allowed.</p>")); return; }
        if (contentLength < 0 || contentLength > MAX_REQUEST) { send(out, 413, "Too large", page("Error", "<p>Request too large.</p>")); return; }

        Map<String, String> form = parseForm(new String(readBody(in, contentLength), UTF8));
        if (!pin.equals(form.get("pin"))) {
            badPins++;
            if (badPins >= MAX_BAD_PINS) {
                stopReason = "too many wrong PINs";
                running = false;
                send(out, 403, "Forbidden", page("Locked", "<p>Too many wrong PINs. Web setup is now off; "
                        + "reopen it on the radio.</p>"));
                return;
            }
            send(out, 403, "Forbidden", loginPage("Wrong PIN."));
            return;
        }
        badPins = 0;
        if ("save".equals(form.get("action"))) {
            String err = validate(form);
            if (err != null) { send(out, 200, "OK", settingsPage(err, true)); return; }
            boolean changed = store(form);
            send(out, 200, "OK", settingsPage(changed ? "Saved. The radio is reconnecting." : "No changes.", false));
            if (changed) events.onSaved();
            return;
        }
        send(out, 200, "OK", settingsPage(null, false));
    }

    /** Returns an error message, or null when the form is valid. */
    String validate(Map<String, String> f) {
        String host = trim(f.get(HOST));
        String port = trim(f.get(PORT));
        String user = trim(f.get(USER));
        String pass = f.get(PASS) == null ? "" : f.get(PASS);
        String dial = trim(f.get(DIAL));
        if (host.length() == 0 || host.indexOf(' ') >= 0 || host.length() > 253) return "Host is required, with no spaces.";
        int p;
        try { p = Integer.parseInt(port); } catch (NumberFormatException e) { p = -1; }
        if (p < 1 || p > 65535) return "Port must be 1-65535.";
        if (user.length() == 0 || user.length() > 64) return "User is required.";
        if (dial.length() == 0 || dial.length() > 64) return "Dial string is required.";
        if (pass.length() > 128) return "Password too long.";
        if (pass.length() == 0 && store.get(PASS).length() == 0) return "Password is required.";
        return null;
    }

    /** Stores a validated form. Returns true if any setting actually changed. */
    boolean store(Map<String, String> f) {
        boolean changed = false;
        changed |= put(HOST, trim(f.get(HOST)));
        changed |= put(PORT, String.valueOf(Integer.parseInt(trim(f.get(PORT)))));
        changed |= put(USER, trim(f.get(USER)));
        changed |= put(DIAL, trim(f.get(DIAL)));
        String pass = f.get(PASS) == null ? "" : f.get(PASS);
        if (pass.length() > 0) changed |= put(PASS, pass); // blank keeps the current password
        return changed;
    }

    private boolean put(String key, String value) {
        if (value.equals(store.get(key))) return false;
        store.put(key, value);
        return true;
    }

    private static byte[] readHead(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int state = 0;
        while (b.size() < MAX_REQUEST) {
            int c = in.read();
            if (c < 0) return null;
            b.write(c);
            // look for \r\n\r\n
            if ((state == 0 || state == 2) && c == '\r') state++;
            else if ((state == 1 || state == 3) && c == '\n') state++;
            else state = c == '\r' ? 1 : 0;
            if (state == 4) {
                byte[] all = b.toByteArray();
                byte[] head = new byte[all.length - 4];
                System.arraycopy(all, 0, head, 0, head.length);
                return head;
            }
        }
        return null;
    }

    private static byte[] readBody(InputStream in, int len) throws IOException {
        byte[] body = new byte[len];
        int got = 0;
        while (got < len) {
            int n = in.read(body, got, len - got);
            if (n < 0) break;
            got += n;
        }
        if (got == len) return body;
        byte[] cut = new byte[got];
        System.arraycopy(body, 0, cut, 0, got);
        return cut;
    }

    static Map<String, String> parseForm(String body) {
        Map<String, String> m = new HashMap<String, String>();
        for (String pair : body.split("&")) {
            if (pair.length() == 0) continue;
            int e = pair.indexOf('=');
            String k = e < 0 ? pair : pair.substring(0, e);
            String v = e < 0 ? "" : pair.substring(e + 1);
            try {
                m.put(URLDecoder.decode(k, "UTF-8"), URLDecoder.decode(v, "UTF-8"));
            } catch (UnsupportedEncodingException | IllegalArgumentException ignored) {
            }
        }
        return m;
    }

    private static void send(OutputStream out, int code, String reason, String html) throws IOException {
        byte[] body = html.getBytes(UTF8);
        String head = "HTTP/1.0 " + code + " " + reason + "\r\n"
                + "Content-Type: text/html; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "X-Frame-Options: DENY\r\n"
                + "Referrer-Policy: no-referrer\r\n"
                + "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; form-action 'self'\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(UTF8));
        out.write(body);
        out.flush();
    }

    // ------------------------------------------------------------------ pages

    private String loginPage(String err) {
        return page("Panel AllStar setup",
                (err != null ? "<p class=\"err\">" + esc(err) + "</p>" : "")
                        + "<p>Enter the PIN shown on the radio's Web setup screen.</p>"
                        + "<form method=\"post\" action=\"/\">"
                        + "<label>PIN<input name=\"pin\" inputmode=\"numeric\" autocomplete=\"off\" maxlength=\"6\" autofocus></label>"
                        + "<button>Continue</button></form>");
    }

    private String settingsPage(String msg, boolean isError) {
        boolean passSet = store.get(PASS).length() > 0;
        return page("Panel AllStar setup",
                (msg != null ? "<p class=\"" + (isError ? "err" : "ok") + "\">" + esc(msg) + "</p>" : "")
                        + "<form method=\"post\" action=\"/\" autocomplete=\"off\">"
                        + "<input type=\"hidden\" name=\"pin\" value=\"" + esc(pin) + "\">"
                        + "<input type=\"hidden\" name=\"action\" value=\"save\">"
                        + field("Host", HOST, store.get(HOST), "text")
                        + field("Port", PORT, store.get(PORT), "number")
                        + field("IAX username", USER, store.get(USER), "text")
                        + "<label>IAX password<input name=\"pass\" type=\"password\" autocomplete=\"new-password\" placeholder=\""
                        + (passSet ? "unchanged if blank" : "required") + "\"></label>"
                        + field("Dial string (node or ext@context)", DIAL, store.get(DIAL), "text")
                        + "<button>Save</button></form>"
                        + "<p class=\"note\">The PTT key is set on the radio (Setup, PTT). "
                        + "Transmitting requires your amateur radio license.</p>");
    }

    private static String field(String label, String name, String value, String type) {
        return "<label>" + esc(label) + "<input name=\"" + name + "\" type=\"" + type + "\" value=\""
                + esc(value) + "\" autocapitalize=\"off\" spellcheck=\"false\"></label>";
    }

    private static String page(String title, String body) {
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>" + esc(title) + "</title><style>"
                + "body{font-family:system-ui,sans-serif;max-width:28rem;margin:1.5rem auto;padding:0 1rem;background:#111;color:#eee}"
                + "h1{font-size:1.3rem}label{display:block;margin:.8rem 0;font-size:.9rem;color:#ccc}"
                + "input{display:block;width:100%;box-sizing:border-box;margin-top:.25rem;padding:.5rem;font-size:1rem;"
                + "background:#222;color:#fff;border:1px solid #666;border-radius:4px}"
                + "input:focus{outline:2px solid #ffd000}"
                + "button{margin-top:1rem;padding:.6rem 1.4rem;font-size:1rem;font-weight:bold;background:#ffd000;color:#000;"
                + "border:0;border-radius:4px}.err{color:#ff8060}.ok{color:#60ff60}.note{color:#999;font-size:.85rem}"
                + "</style></head><body><h1>" + esc(title) + "</h1>" + body + "</body></html>";
    }

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': b.append("&amp;"); break;
                case '<': b.append("&lt;"); break;
                case '>': b.append("&gt;"); break;
                case '"': b.append("&quot;"); break;
                case '\'': b.append("&#39;"); break;
                default: b.append(c);
            }
        }
        return b.toString();
    }

    private static String trim(String s) { return s == null ? "" : s.trim(); }
}
