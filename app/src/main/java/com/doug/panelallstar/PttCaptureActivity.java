package com.doug.panelallstar;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.os.Handler;
import android.view.KeyEvent;
import android.widget.TextView;

/** Learns the PTT key: the operator presses the side key and its keyCode is saved. */
public final class PttCaptureActivity extends Activity {

    private TextView current, result;
    private final Handler handler = new Handler();
    private boolean saved;

    private final BroadcastReceiver romPtt = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (!saved) result.setText("Radio sent " + i.getAction() + " but no key event");
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_ptt);
        current = (TextView) findViewById(R.id.current);
        result = (TextView) findViewById(R.id.result);
        int k = Prefs.pttKey(this);
        current.setText("Now: " + (k < 0 ? "not set" : name(k) + " (" + k + ")"));
    }

    @Override protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter();
        f.addAction(LinkService.ROM_PTT_DOWN);
        f.addAction(LinkService.ROM_PTT_UP);
        registerReceiver(romPtt, f);
    }

    @Override protected void onPause() {
        unregisterReceiver(romPtt);
        super.onPause();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        if (code == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP) finish();
            return true;
        }
        if (e.getAction() != KeyEvent.ACTION_DOWN || e.getRepeatCount() != 0 || saved) return true;
        if (isNavigation(code)) {
            result.setText(name(code) + " is a navigation key. Use the side key.");
            return true;
        }
        Prefs.setPttKey(this, code);
        saved = true;
        result.setText("Saved " + name(code) + " (" + code + ")");
        handler.postDelayed(new Runnable() {
            @Override public void run() { finish(); }
        }, 1200);
        return true;
    }

    static boolean isNavigation(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_HOME:
            case KeyEvent.KEYCODE_POWER:
            case KeyEvent.KEYCODE_MENU:
                return true;
            default:
                return false;
        }
    }

    static String name(int code) { return KeyEvent.keyCodeToString(code).replace("KEYCODE_", ""); }
}
