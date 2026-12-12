package com.doug.panelallstar;

import android.app.Activity;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.TextView;

/** Edits one setting. Kept to a few lines at the top so the on-screen keyboard leaves it visible. */
public final class FieldActivity extends Activity {
    static final String EXTRA_KEY = "key";
    static final String EXTRA_LABEL = "label";
    static final String EXTRA_INPUT = "input";

    private String key;
    private EditText value;
    private TextView hint;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_field);
        key = getIntent().getStringExtra(EXTRA_KEY);
        ((TextView) findViewById(R.id.label)).setText(getIntent().getStringExtra(EXTRA_LABEL));
        value = (EditText) findViewById(R.id.value);
        hint = (TextView) findViewById(R.id.hint);
        value.setInputType(getIntent().getIntExtra(EXTRA_INPUT, EditorInfo.TYPE_CLASS_TEXT));
        value.setText(Prefs.get(this, key));
        value.setSelection(value.getText().length());
        value.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId, KeyEvent e) {
                if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_NULL) {
                    save();
                    return true;
                }
                return false;
            }
        });
        findViewById(R.id.btn_save).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { save(); }
        });
        findViewById(R.id.btn_cancel).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        value.requestFocus();
    }

    private void save() {
        String v = value.getText().toString();
        if (!Prefs.PASS.equals(key)) v = v.trim();
        if (Prefs.PORT.equals(key)) {
            int p;
            try { p = Integer.parseInt(v); } catch (NumberFormatException e) { p = -1; }
            if (p < 1 || p > 65535) { hint.setText("Port 1-65535"); return; }
        }
        if (Prefs.HOST.equals(key) && v.indexOf(' ') >= 0) { hint.setText("No spaces in host"); return; }
        Prefs.put(this, key, v);
        finish();
    }
}
