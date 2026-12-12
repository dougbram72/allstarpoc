package com.doug.panelallstar;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.widget.TextView;

import com.doug.panelallstar.web.WebSetupServer;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

/**
 * Runs the settings web page only while this screen is open (and at most 10 minutes). Shows the address
 * and a fresh PIN; the screen stays on meanwhile.
 */
public final class WebSetupActivity extends Activity {

    private static final int FIRST_PORT = 8080;
    private static final long LIFETIME_MS = 10 * 60 * 1000L;

    private TextView url, pin, status;
    private WebSetupServer server;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_web);
        url = (TextView) findViewById(R.id.url);
        pin = (TextView) findViewById(R.id.pin);
        status = (TextView) findViewById(R.id.status);
    }

    @Override protected void onStart() {
        super.onStart();
        startServer();
    }

    @Override protected void onStop() {
        if (server != null) server.stop();
        server = null;
        super.onStop();
    }

    private void startServer() {
        WebSetupServer.Store store = new WebSetupServer.Store() {
            @Override public String get(String key) { return Prefs.get(WebSetupActivity.this, key); }
            @Override public void put(String key, String value) { Prefs.put(WebSetupActivity.this, key, value); }
        };
        final WebSetupServer[] self = new WebSetupServer[1];
        final WebSetupServer s = new WebSetupServer(store, new WebSetupServer.Events() {
            @Override public void onSaved() {
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        status.setText("Saved from browser");
                        startService(new Intent(WebSetupActivity.this, LinkService.class)
                                .setAction(LinkService.ACTION_RECONNECT));
                    }
                });
            }

            @Override public void onStopped(final String why) {
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (server != self[0]) return; // stopped by onStop
                        server = null;
                        url.setText("Web setup off");
                        pin.setText("");
                        status.setText(why + ". Reopen to restart.");
                    }
                });
            }
        }, LIFETIME_MS);
        self[0] = s;
        for (int port = FIRST_PORT; port < FIRST_PORT + 10; port++) {
            try {
                s.start(port);
                server = s;
                break;
            } catch (IOException ignored) {
            }
        }
        if (server == null) {
            url.setText("Web setup failed");
            status.setText("No free port 8080-8089");
            return;
        }
        String ip = wifiAddress();
        url.setText(ip == null ? "No network" : "http://" + ip + (server.port() == 80 ? "" : ":" + server.port()));
        pin.setText("PIN " + server.pin());
        status.setText("Off after 10 min or BACK");
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP) finish();
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    /** IPv4 address of the Wi-Fi (or first non-loopback) interface. No extra permission needed. */
    static String wifiAddress() {
        String fallback = null;
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    if (ni.getName().startsWith("wlan")) return a.getHostAddress();
                    if (fallback == null) fallback = a.getHostAddress();
                }
            }
        } catch (Exception ignored) {
        }
        return fallback;
    }
}
