package com.doug.panelallstar;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import com.doug.panelallstar.iax.IaxClient;
import com.doug.panelallstar.iax.Ulaw;

import java.util.ArrayList;
import java.util.List;

/**
 * Owns the IAX2 link, audio, wake lock and audio focus so receive keeps working with the screen off.
 * The activity binds to it for status and PTT.
 */
public final class LinkService extends Service implements AudioEngine.Sink {

    static final String TAG = "PanelAllStar";
    static final String ACTION_RECONNECT = "com.doug.panelallstar.RECONNECT";

    /**
     * Broadcasts this radio's firmware sends for its PTT side key (found in the ROM's key policy).
     * Used only as a fallback while the screen is off or our screen is in front, so a PTT press meant
     * for Zello does not also key this app.
     */
    static final String ROM_PTT_DOWN = "unipro.hotkey.ptt.down";
    static final String ROM_PTT_UP = "unipro.hotkey.ptt.up";

    private static final long TX_TIMEOUT_MS = 180000;    // time-out timer, like a radio
    private static final long RX_HANG_MS = 400;
    private static final int RX_ENERGY_THRESHOLD = 250;  // mean |pcm| that counts as signal

    enum State { OFFLINE, REGISTERING, REGISTERED, CONNECTED, RECEIVING, TRANSMITTING, ERROR }

    interface StatusListener { void onStatus(LinkService s); }

    final class LocalBinder extends Binder {
        LinkService service() { return LinkService.this; }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<StatusListener> listeners = new ArrayList<StatusListener>();

    private IaxClient client;
    /** Settings the running client was started with; a reconnect request with the same settings is ignored. */
    private String clientSignature = "";
    private AudioEngine audio;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private AudioManager audioManager;
    private boolean haveFocus;
    private boolean foreground;

    // main-thread state
    private IaxClient.Phase phase = IaxClient.Phase.OFFLINE;
    private String detail = "";
    private String error = "";
    private boolean pttDown;
    private boolean uiResumed;
    private boolean uiFrontWhenAsleep;
    private long txStartedAt;

    // written from the network thread
    private volatile boolean remoteKeyed;
    private volatile long lastRxSignalAt;
    private volatile boolean callUp;

    private final AudioManager.OnAudioFocusChangeListener focusListener =
            new AudioManager.OnAudioFocusChangeListener() {
                @Override public void onAudioFocusChange(int change) {
                    Log.i(TAG, "audio focus change " + change);
                }
            };

    private final BroadcastReceiver romPtt = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            Log.i(TAG, "ROM PTT broadcast " + a + " ui=" + uiResumed + " frontWhenAsleep=" + uiFrontWhenAsleep);
            // The ROM wakes the screen before it broadcasts, so "screen is on" says nothing here. Act only
            // if our main screen is in front, or was in front when the radio went to sleep. Otherwise
            // another app (e.g. Zello) owns the key: leave it alone.
            if (!uiResumed && !uiFrontWhenAsleep) return;
            if (ROM_PTT_DOWN.equals(a)) setPtt(true);
            else if (ROM_PTT_UP.equals(a)) setPtt(false);
        }
    };

    private final Runnable rxPoll = new Runnable() {
        @Override public void run() {
            publish();
            if (callUp) main.postDelayed(this, 150);
        }
    };

    private final Runnable txTimeout = new Runnable() {
        @Override public void run() {
            if (pttDown) {
                setPtt(false);
                error = "TX time-out (" + (TX_TIMEOUT_MS / 1000) + " s)";
                publish();
            }
        }
    };

    // ------------------------------------------------------------------ lifecycle

    @Override public void onCreate() {
        super.onCreate();
        audio = new AudioEngine(this);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PanelAllStar:link");
        wakeLock.setReferenceCounted(false);
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm != null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PanelAllStar:link");
            wifiLock.setReferenceCounted(false);
        }
        IntentFilter f = new IntentFilter();
        f.addAction(ROM_PTT_DOWN);
        f.addAction(ROM_PTT_UP);
        registerReceiver(romPtt, f);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        boolean reconnect = intent != null && ACTION_RECONNECT.equals(intent.getAction());
        if (client == null) startClient();
        else if (reconnect && !Prefs.connectionSignature(this).equals(clientSignature)) restartClient();
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override public void onDestroy() {
        unregisterReceiver(romPtt);
        main.removeCallbacksAndMessages(null);
        IaxClient c = client;
        client = null;
        if (c != null) c.shutdown(); // network thread sends HANGUP and REGREL on its own
        audio.release();
        abandonFocus();
        releaseLocks();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ control

    private void startClient() {
        error = "";
        if (!Prefs.isComplete(this)) {
            phase = IaxClient.Phase.OFFLINE;
            detail = "";
            error = "Setup: host, user, pass, dial";
            publish();
            return;
        }
        IaxClient.Config cfg = Prefs.config(this);
        clientSignature = Prefs.connectionSignature(this);
        client = new IaxClient(cfg, new NetListener());
        acquireLocks();
        goForeground();
        client.start();
        publish();
    }

    /** True while the link is running or retrying; false after Disconnect or before setup is complete. */
    boolean isLinkActive() { return client != null; }

    void restartClient() {
        final IaxClient old = client;
        client = null;
        stopCallAudio();
        if (old == null) { startClient(); return; }
        old.shutdown();
        new Thread(new Runnable() {
            @Override public void run() {
                old.join(4000);
                main.post(new Runnable() {
                    @Override public void run() { if (client == null) startClient(); }
                });
            }
        }, "restart").start();
    }

    /** Exit: hang up, unregister, release everything and stop the service. */
    void shutdownAndStop() {
        final IaxClient c = client;
        client = null;
        setPtt(false);
        stopCallAudio();
        error = "Disconnected";
        publish();
        if (c == null) { finishStop(); return; }
        c.shutdown();
        new Thread(new Runnable() {
            @Override public void run() {
                c.join(4000);
                main.post(new Runnable() {
                    @Override public void run() { finishStop(); }
                });
            }
        }, "exit").start();
    }

    private void finishStop() {
        if (client != null) return; // the operator pressed Connect again meanwhile
        audio.release();
        releaseLocks();
        stopForeground(true);
        foreground = false;
        stopSelf();
    }

    /** PTT from the activity key handler or the ROM broadcast. Idempotent. Main thread only. */
    void setPtt(boolean down) {
        if (down == pttDown) return;
        IaxClient c = client;
        if (down) {
            if (c == null || !c.isCallUp()) {
                error = "Not connected: no TX";
                publish();
                return;
            }
            if (!audio.startTx()) { publish(); return; }
            pttDown = true;
            txStartedAt = SystemClock.elapsedRealtime();
            c.setPtt(true);
            main.postDelayed(txTimeout, TX_TIMEOUT_MS);
            if (error.startsWith("Not connected") || error.startsWith("TX time-out")) error = "";
        } else {
            pttDown = false;
            main.removeCallbacks(txTimeout);
            audio.stopTx();
            if (c != null) c.setPtt(false);
        }
        publish();
    }

    /**
     * @param pausedBySleep true when the main screen paused because the display went off, so it is still
     *                      the app in front and the side key (delivered as a ROM broadcast) is ours.
     */
    void setUiResumed(boolean resumed, boolean pausedBySleep) {
        uiResumed = resumed;
        uiFrontWhenAsleep = !resumed && pausedBySleep;
        // Another app came to the front: never leave the transmitter keyed behind the operator's back.
        if (!resumed && !pausedBySleep && pttDown) setPtt(false);
    }

    void addListener(StatusListener l) { listeners.add(l); l.onStatus(this); }

    void removeListener(StatusListener l) { listeners.remove(l); }

    // ------------------------------------------------------------------ status for the UI

    State state() {
        switch (phase) {
            case REGISTERING: return State.REGISTERING;
            case REGISTERED: return State.REGISTERED;
            case ERROR: return State.ERROR;
            case CONNECTED:
                if (pttDown) return State.TRANSMITTING;
                if (remoteKeyed || SystemClock.elapsedRealtime() - lastRxSignalAt < RX_HANG_MS) return State.RECEIVING;
                return State.CONNECTED;
            default: return State.OFFLINE;
        }
    }

    String nodeLine() {
        String dial = Prefs.get(this, Prefs.DIAL);
        String host = Prefs.get(this, Prefs.HOST);
        if (dial.length() == 0 && host.length() == 0) return "No node set";
        return (dial.length() > 0 ? dial : "?") + (host.length() > 0 ? " @ " + host : "");
    }

    String errorLine() {
        if (error.length() > 0) return error;
        if (phase == IaxClient.Phase.ERROR) return detail;
        if (Prefs.pttKey(this) < 0) return "PTT key not set (Setup)";
        if (!HomeGuideActivity.isDefaultHome(this)) return "Not home app: Setup > Set as home";
        if (phase == IaxClient.Phase.REGISTERED) return detail;
        return "";
    }

    private void publish() {
        for (StatusListener l : new ArrayList<StatusListener>(listeners)) l.onStatus(this);
        updateNotification();
    }

    // ------------------------------------------------------------------ audio sink (capture thread)

    @Override public void onFrame(byte[] ulaw) {
        IaxClient c = client;
        if (c != null && pttDown) c.sendVoice(ulaw, 0, ulaw.length);
    }

    @Override public void onAudioError(final String msg) {
        main.post(new Runnable() {
            @Override public void run() {
                error = msg;
                setPtt(false);
                publish();
            }
        });
    }

    // ------------------------------------------------------------------ network listener

    private final class NetListener implements IaxClient.Listener {
        @Override public void onPhase(final IaxClient.Phase p, final String d) {
            Log.i(TAG, "phase " + p + " " + d);
            callUp = p == IaxClient.Phase.CONNECTED;
            main.post(new Runnable() {
                @Override public void run() {
                    IaxClient.Phase was = phase;
                    phase = p;
                    detail = d;
                    if (p == IaxClient.Phase.CONNECTED && was != p) {
                        error = "";
                        requestFocus();
                        audio.startRx();
                        main.removeCallbacks(rxPoll);
                        main.post(rxPoll);
                    } else if (p != IaxClient.Phase.CONNECTED && was == IaxClient.Phase.CONNECTED) {
                        stopCallAudio();
                    }
                    publish();
                }
            });
        }

        @Override public void onVoice(byte[] ulaw, int off, int len) {
            if (pttDown) return; // half duplex: ignore receive while transmitting
            long sum = 0;
            for (int i = 0; i < len; i++) sum += Math.abs(Ulaw.decode(ulaw[off + i]));
            if (len > 0 && sum / len > RX_ENERGY_THRESHOLD) lastRxSignalAt = SystemClock.elapsedRealtime();
            audio.play(ulaw, off, len);
        }

        @Override public void onRemoteKey(boolean keyed) {
            remoteKeyed = keyed;
            Log.i(TAG, "remote " + (keyed ? "KEY" : "UNKEY"));
        }

        @Override public void onLog(String line) { Log.i(TAG, line); }
    }

    private void stopCallAudio() {
        remoteKeyed = false;
        callUp = false;
        if (pttDown) {
            pttDown = false;
            main.removeCallbacks(txTimeout);
        }
        audio.stopTx();
        audio.stopRx();
        abandonFocus();
        main.removeCallbacks(rxPoll);
    }

    // ------------------------------------------------------------------ system resources

    private void requestFocus() {
        if (haveFocus) return;
        int r = audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        haveFocus = r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        Log.i(TAG, "audio focus " + (haveFocus ? "granted" : "denied"));
    }

    private void abandonFocus() {
        if (!haveFocus) return;
        audioManager.abandonAudioFocus(focusListener);
        haveFocus = false;
    }

    private void acquireLocks() {
        if (!wakeLock.isHeld()) wakeLock.acquire();
        if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
    }

    private void releaseLocks() {
        if (wakeLock.isHeld()) wakeLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(state().name().toLowerCase() + "  " + nodeLine())
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
    }

    private void goForeground() {
        startForeground(1, buildNotification());
        foreground = true;
    }

    private State lastNotified;

    private void updateNotification() {
        if (!foreground) return;
        State s = state();
        if (s == lastNotified) return;
        lastNotified = s;
        android.app.NotificationManager nm =
                (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(1, buildNotification());
    }
}
