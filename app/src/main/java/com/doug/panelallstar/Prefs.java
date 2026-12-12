package com.doug.panelallstar;

import android.content.Context;
import android.content.SharedPreferences;

import com.doug.panelallstar.iax.Iax;
import com.doug.panelallstar.iax.IaxClient;

/** All node settings come from the operator; nothing is filled in by default except the port. */
final class Prefs {
    private Prefs() {}

    static final String HOST = "host";
    static final String PORT = "port";
    static final String USER = "user";
    static final String PASS = "pass";
    static final String DIAL = "dial";
    static final String PTT_KEY = "ptt_key";
    static final String KEY_FRAMES = "key_frames";

    static SharedPreferences sp(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE);
    }

    static String get(Context c, String k) {
        if (PORT.equals(k)) return String.valueOf(sp(c).getInt(PORT, Iax.DEFAULT_PORT));
        return sp(c).getString(k, "");
    }

    static void put(Context c, String k, String v) {
        SharedPreferences.Editor e = sp(c).edit();
        if (PORT.equals(k)) e.putInt(PORT, Integer.parseInt(v));
        else e.putString(k, v);
        e.commit();
    }

    static int pttKey(Context c) { return sp(c).getInt(PTT_KEY, -1); }

    static void setPttKey(Context c, int code) { sp(c).edit().putInt(PTT_KEY, code).commit(); }

    static boolean isComplete(Context c) {
        return get(c, HOST).length() > 0 && get(c, USER).length() > 0
                && get(c, PASS).length() > 0 && get(c, DIAL).length() > 0;
    }

    static IaxClient.Config config(Context c) {
        IaxClient.Config cfg = new IaxClient.Config();
        cfg.host = get(c, HOST).trim();
        cfg.port = sp(c).getInt(PORT, Iax.DEFAULT_PORT);
        cfg.username = get(c, USER).trim();
        cfg.password = get(c, PASS);
        cfg.dialString = get(c, DIAL).trim();
        cfg.sendKeyFrames = sp(c).getBoolean(KEY_FRAMES, true);
        return cfg;
    }

    /** Fingerprint of the connection settings, to detect changes that need a reconnect. */
    static String connectionSignature(Context c) {
        return get(c, HOST) + "|" + get(c, PORT) + "|" + get(c, USER) + "|" + get(c, PASS) + "|" + get(c, DIAL);
    }
}
