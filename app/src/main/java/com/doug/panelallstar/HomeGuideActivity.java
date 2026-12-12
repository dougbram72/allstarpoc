package com.doug.panelallstar;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.view.KeyEvent;
import android.widget.TextView;

/**
 * Walks the operator through Android's "Select a Home app" dialog with the d-pad. That dialog is a system
 * screen we cannot change. On this 160x128 panel its list is shorter than its rows and the buttons show no
 * focus, so the key sequence is spelled out.
 */
public final class HomeGuideActivity extends Activity {

    /*
     * Android 5.1 shows one of two dialogs (verified on the radio):
     *  - a list of home apps, when nothing was picked "Just once" before. Center checks the highlighted
     *    row; Down scrolls the short list, then reaches the buttons (extra presses stay there).
     *  - "Use Panel AllStar" with JUST ONCE focused, after a "Just once" pick. Center there would mean
     *    Just once, so step 2 is skipped.
     * Either way the last move is Right (to ALWAYS) then Center.
     */
    private static final String STEPS =
            "1 Center: a chooser opens\n"
            + "2 If a list shows: highlight\n   Panel AllStar, Center,\n   then Down 6 times\n"
            + "3 Right, then Center\n   (that is ALWAYS)";

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_home_guide);
        TextView title = (TextView) findViewById(R.id.title);
        TextView steps = (TextView) findViewById(R.id.steps);
        if (isDefaultHome(this)) {
            title.setText("Already the home app");
            steps.setText("Home already opens Panel AllStar.");
            ((TextView) findViewById(R.id.footer)).setText("Center or BACK returns");
        } else {
            title.setText("Set as home app");
            steps.setText(STEPS);
        }
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        if (e.getAction() != KeyEvent.ACTION_UP) return code == KeyEvent.KEYCODE_BACK
                || code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                || super.dispatchKeyEvent(e);
        if (code == KeyEvent.KEYCODE_BACK) { finish(); return true; }
        if ((code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) && !isDefaultHome(this)) {
            startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            finish();
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) { finish(); return true; }
        return super.dispatchKeyEvent(e);
    }

    /** True when the Home key opens Panel AllStar without asking. */
    static boolean isDefaultHome(Context c) {
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo r = c.getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
        return r != null && r.activityInfo != null && c.getPackageName().equals(r.activityInfo.packageName);
    }
}
