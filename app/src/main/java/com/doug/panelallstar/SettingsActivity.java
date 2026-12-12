package com.doug.panelallstar;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/** A d-pad list of settings. Each entry opens a screen that edits exactly one field. */
public final class SettingsActivity extends Activity {

    private static final String[][] FIELDS = {
            // key, label, input type
            {Prefs.HOST, "Host", String.valueOf(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI)},
            {Prefs.PORT, "Port", String.valueOf(InputType.TYPE_CLASS_NUMBER)},
            {Prefs.USER, "User", String.valueOf(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)},
            {Prefs.PASS, "Pass", String.valueOf(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD)},
            {Prefs.DIAL, "Dial", String.valueOf(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)},
    };

    private LinearLayout list;
    private final TextView[] rows = new TextView[FIELDS.length];
    private TextView pttRow;
    private String signatureAtStart;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_settings);
        list = (LinearLayout) findViewById(R.id.list);
        signatureAtStart = Prefs.connectionSignature(this);
        for (int i = 0; i < FIELDS.length; i++) {
            final String[] f = FIELDS[i];
            rows[i] = addRow(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    Intent it = new Intent(SettingsActivity.this, FieldActivity.class);
                    it.putExtra(FieldActivity.EXTRA_KEY, f[0]);
                    it.putExtra(FieldActivity.EXTRA_LABEL, f[1]);
                    it.putExtra(FieldActivity.EXTRA_INPUT, Integer.parseInt(f[2]));
                    startActivity(it);
                }
            });
        }
        pttRow = addRow(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(SettingsActivity.this, PttCaptureActivity.class));
            }
        });
        TextView web = addRow(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(SettingsActivity.this, WebSetupActivity.class));
            }
        });
        web.setText("Web setup");
        TextView home = addRow(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(SettingsActivity.this, HomeGuideActivity.class));
            }
        });
        home.setText("Set as home");
        TextView radio = addRow(new View.OnClickListener() {
            @Override public void onClick(View v) { openRadioSettings(); }
        });
        radio.setText("Radio settings");
        TextView stock = addRow(new View.OnClickListener() {
            @Override public void onClick(View v) { openStockLauncher(); }
        });
        stock.setText("Stock launcher");
        TextView done = addRow(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        done.setText(R.string.done);
        rows[0].requestFocus();
    }

    private TextView addRow(View.OnClickListener l) {
        TextView t = (TextView) LayoutInflater.from(this).inflate(R.layout.row, list, false);
        t.setOnClickListener(l);
        list.addView(t);
        return t;
    }

    /** The radio's own settings app (Wi-Fi, volume, screen timeout...), else Android's settings. */
    private void openRadioSettings() {
        Intent i = getPackageManager().getLaunchIntentForPackage("cc.unipro.usettings");
        if (i == null) i = new Intent(android.provider.Settings.ACTION_SETTINGS);
        try {
            startActivity(i);
        } catch (RuntimeException e) {
            android.widget.Toast.makeText(this, "No settings app", android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * Escape hatch: stop being the default home screen and open the stock launcher. The next Home press asks
     * which home app to use. The link keeps running in the background service.
     */
    private void openStockLauncher() {
        getPackageManager().clearPackagePreferredActivities(getPackageName());
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .setPackage("com.android.launcher3").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
        } catch (RuntimeException e) {
            android.widget.Toast.makeText(this, "Stock launcher not found", android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        for (int i = 0; i < FIELDS.length; i++) {
            String v = Prefs.get(this, FIELDS[i][0]);
            if (Prefs.PASS.equals(FIELDS[i][0]) && v.length() > 0) v = "set";
            rows[i].setText(FIELDS[i][1] + ": " + (v.length() == 0 ? "-" : v));
        }
        int k = Prefs.pttKey(this);
        pttRow.setText("PTT: " + (k < 0 ? "not set" : KeyEvent.keyCodeToString(k).replace("KEYCODE_", "") + " " + k));
    }

    @Override public void finish() {
        if (!Prefs.connectionSignature(this).equals(signatureAtStart)) {
            startService(new Intent(this, LinkService.class).setAction(LinkService.ACTION_RECONNECT));
        }
        super.finish();
    }
}
