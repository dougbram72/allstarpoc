package com.doug.panelallstar;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

/** Main screen: node, link state, one error line. The PTT key works here even with nothing focused. */
public final class MainActivity extends Activity implements LinkService.StatusListener {

    private TextView node, state, error;
    private View setup, exit;
    private LinkService service;
    private int pttKey = -1;
    private boolean pttHeldByKey;
    private boolean resumed;
    /** Not resumed only because the display is off: we are still the app in front. */
    private boolean pausedBySleep;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) {
            service = ((LinkService.LocalBinder) b).service();
            service.addListener(MainActivity.this);
            // Binding is asynchronous: with the screen off we can pause before this runs, so report
            // the state we already recorded rather than assuming "not asleep".
            service.setUiResumed(resumed, !resumed && pausedBySleep);
        }

        @Override public void onServiceDisconnected(ComponentName n) { service = null; }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        // Launched while the radio is asleep: we are the front app even if onResume never runs.
        pausedBySleep = !isInteractive();
        // Show over the lock screen when the PTT key wakes the radio.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
        setContentView(R.layout.activity_main);
        node = (TextView) findViewById(R.id.node);
        state = (TextView) findViewById(R.id.state);
        error = (TextView) findViewById(R.id.error);
        setup = findViewById(R.id.btn_setup);
        exit = findViewById(R.id.btn_exit);
        setup.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SettingsActivity.class));
            }
        });
        // As the home screen this activity cannot really exit (Android would reopen it), so the button
        // disconnects (hang up, unregister, release the wake lock) and connects again.
        exit.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (service != null && service.isLinkActive()) {
                    service.shutdownAndStop();
                } else {
                    startService(new Intent(MainActivity.this, LinkService.class));
                }
            }
        });
        startService(new Intent(this, LinkService.class));
        bindService(new Intent(this, LinkService.class), conn, Context.BIND_AUTO_CREATE);
        setup.requestFocus();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        pausedBySleep = false;
        pttKey = Prefs.pttKey(this);
        if (service != null) {
            service.setUiResumed(true, false);
            onStatus(service);
        }
    }

    @Override protected void onPause() {
        resumed = false;
        // Paused because the display went off (screen timeout or power key): we are still in front.
        boolean bySleep = !isInteractive();
        pausedBySleep = bySleep;
        if (pttHeldByKey && !bySleep && service != null) service.setPtt(false);
        if (!bySleep) pttHeldByKey = false;
        if (service != null) service.setUiResumed(false, bySleep);
        Log.i(LinkService.TAG, "main paused, bySleep=" + bySleep);
        super.onPause();
    }

    private boolean isInteractive() {
        return ((PowerManager) getSystemService(POWER_SERVICE)).isInteractive();
    }

    @Override protected void onDestroy() {
        if (service != null) service.removeListener(this);
        unbindService(conn);
        super.onDestroy();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        if (pttKey >= 0 && code == pttKey) {
            if (service != null) {
                if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                    pttHeldByKey = true;
                    service.setPtt(true);
                } else if (e.getAction() == KeyEvent.ACTION_UP) {
                    pttHeldByKey = false;
                    service.setPtt(false);
                }
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_BACK) {
            // This is the home screen: there is nothing behind it. Use Disconnect to go offline.
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override public void onStatus(LinkService s) {
        LinkService.State st = s.state();
        node.setText(s.nodeLine());
        state.setText(label(st));
        state.setTextColor(color(st));
        error.setText(s.errorLine());
        ((TextView) exit).setText(s.isLinkActive() ? R.string.disconnect : R.string.connect);
    }

    static String label(LinkService.State s) {
        switch (s) {
            case REGISTERING: return "Registering";
            case REGISTERED: return "Registered";
            case CONNECTED: return "Connected";
            case RECEIVING: return "Receiving";
            case TRANSMITTING: return "TRANSMIT";
            case ERROR: return "Error";
            default: return "Offline";
        }
    }

    static int color(LinkService.State s) {
        switch (s) {
            case REGISTERING: return 0xFFFFE040;
            case REGISTERED: return 0xFF40E0FF;
            case CONNECTED: return 0xFF40FF40;
            case RECEIVING: return 0xFFFFFFFF;
            case TRANSMITTING: return 0xFFFF3030;
            case ERROR: return 0xFFFF8030;
            default: return 0xFFB0B0B0;
        }
    }
}
