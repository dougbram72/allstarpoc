package com.doug.panelallstar;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;

/**
 * The lower side key (FN3, scan 59, keycode 266) has no function in this radio's firmware; the firmware only
 * broadcasts it as {@value #ACTION}. Pressing it brings Panel AllStar's main screen to the front from any
 * screen. This is the way back if the home-screen choice is ever lost.
 *
 * While the radio is asleep the firmware drops this key (no broadcast, no wake-up; only PTT wakes this
 * radio), so the display has to be woken first with the power key.
 */
public final class AppKeyReceiver extends BroadcastReceiver {

    static final String ACTION = "unipro.hotkey.p3.down";
    private static long lastAt;

    @Override public void onReceive(Context c, Intent intent) {
        if (!ACTION.equals(intent.getAction())) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastAt < 700) return; // the firmware can repeat a held key
        lastAt = now;
        Log.i(LinkService.TAG, "app key: bring to front");

        // MainActivity is singleTask: CLEAR_TOP also closes Setup screens left open above it.
        c.startActivity(new Intent(c, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
    }
}
