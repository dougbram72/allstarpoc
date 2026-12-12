package com.doug.panelallstar.web;

import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class WebSetupServerTest {

    private final Map<String, String> prefs = new HashMap<String, String>();
    private final AtomicInteger saves = new AtomicInteger();
    private volatile String stopped;
    private WebSetupServer server;

    @Before public void setUp() throws Exception {
        prefs.put("host", "old.example");
        prefs.put("port", "4569");
        prefs.put("user", "olduser");
        prefs.put("pass", "s3cret-old");
        prefs.put("dial", "1999");
        server = new WebSetupServer(new WebSetupServer.Store() {
            @Override public String get(String k) { String v = prefs.get(k); return v == null ? "" : v; }
            @Override public void put(String k, String v) { prefs.put(k, v); }
        }, new WebSetupServer.Events() {
            @Override public void onSaved() { saves.incrementAndGet(); }
            @Override public void onStopped(String why) { stopped = why; }
        }, 60000);
        server.start(0);
    }

    @After public void tearDown() { server.stop(); }

    private String http(String method, String body) throws Exception {
        Socket s = new Socket("127.0.0.1", server.port());
        try {
            OutputStream o = s.getOutputStream();
            byte[] b = body == null ? new byte[0] : body.getBytes("UTF-8");
            o.write((method + " / HTTP/1.0\r\nHost: x\r\nContent-Type: application/x-www-form-urlencoded\r\n"
                    + "Content-Length: " + b.length + "\r\n\r\n").getBytes("UTF-8"));
            o.write(b);
            o.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream r = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) r.write(buf, 0, n);
            return r.toString("UTF-8");
        } finally {
            s.close();
        }
    }

    private static String form(String... kv) throws Exception {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < kv.length; i += 2) {
            if (b.length() > 0) b.append('&');
            b.append(URLEncoder.encode(kv[i], "UTF-8")).append('=').append(URLEncoder.encode(kv[i + 1], "UTF-8"));
        }
        return b.toString();
    }

    @Test public void getShowsOnlyPinForm() throws Exception {
        String r = http("GET", null);
        assertTrue(r.startsWith("HTTP/1.0 200"));
        assertTrue(r.contains("name=\"pin\""));
        assertFalse(r.contains("old.example"));
        assertFalse(r.contains("olduser"));
    }

    @Test public void wrongPinIsRefusedAndLocksOutAfterFive() throws Exception {
        String bad = server.pin().equals("000000") ? "111111" : "000000";
        for (int i = 0; i < 4; i++) {
            String r = http("POST", form("pin", bad));
            assertTrue(r.startsWith("HTTP/1.0 403"));
            assertFalse(r.contains("old.example"));
        }
        String r = http("POST", form("pin", bad));
        assertTrue(r.contains("Too many wrong PINs"));
        for (int i = 0; i < 40 && stopped == null; i++) Thread.sleep(100);
        assertEquals("too many wrong PINs", stopped);
    }

    @Test public void rightPinShowsSettingsButNeverThePassword() throws Exception {
        String r = http("POST", form("pin", server.pin()));
        assertTrue(r.startsWith("HTTP/1.0 200"));
        assertTrue(r.contains("value=\"old.example\""));
        assertTrue(r.contains("value=\"olduser\""));
        assertFalse(r.contains("s3cret-old"));
    }

    @Test public void saveStoresValuesAndBlankPasswordKeepsOld() throws Exception {
        String r = http("POST", form("pin", server.pin(), "action", "save", "host", " node.example.org ",
                "port", "4570", "user", "radio1", "pass", "", "dial", "2000@radio"));
        assertTrue(r, r.contains("Saved"));
        assertEquals("node.example.org", prefs.get("host"));
        assertEquals("4570", prefs.get("port"));
        assertEquals("radio1", prefs.get("user"));
        assertEquals("2000@radio", prefs.get("dial"));
        assertEquals("s3cret-old", prefs.get("pass"));
        assertEquals(1, saves.get());
        assertFalse(r.contains("s3cret-old"));

        http("POST", form("pin", server.pin(), "action", "save", "host", "h", "port", "4569",
                "user", "u", "pass", "new pass", "dial", "1"));
        assertEquals("new pass", prefs.get("pass"));
    }

    @Test public void unchangedSaveSaysNoChangesAndDoesNotReconnect() throws Exception {
        String r = http("POST", form("pin", server.pin(), "action", "save", "host", "old.example",
                "port", "4569", "user", "olduser", "pass", "", "dial", "1999"));
        assertTrue(r, r.contains("No changes."));
        assertFalse(r.contains("reconnecting"));
        assertEquals(0, saves.get());
        r = http("POST", form("pin", server.pin(), "action", "save", "host", "old.example",
                "port", "4569", "user", "olduser", "pass", "s3cret-old", "dial", "1999"));
        assertTrue("same password retyped is not a change", r.contains("No changes."));
        assertEquals(0, saves.get());
    }

    @Test public void invalidInputIsRejectedWithoutSaving() throws Exception {
        String r = http("POST", form("pin", server.pin(), "action", "save", "host", "a b",
                "port", "4569", "user", "u", "pass", "", "dial", "1"));
        assertTrue(r.contains("Host is required"));
        r = http("POST", form("pin", server.pin(), "action", "save", "host", "h",
                "port", "99999", "user", "u", "pass", "", "dial", "1"));
        assertTrue(r.contains("Port must be"));
        assertEquals("old.example", prefs.get("host"));
        assertEquals(0, saves.get());
    }

    @Test public void valuesAreHtmlEscaped() throws Exception {
        prefs.put("dial", "\"><script>x</script>");
        String r = http("POST", form("pin", server.pin()));
        assertFalse(r.contains("<script>x"));
        assertTrue(r.contains("&quot;&gt;&lt;script&gt;"));
    }
}
