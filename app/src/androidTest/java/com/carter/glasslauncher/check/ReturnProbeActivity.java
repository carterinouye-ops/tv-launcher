package com.carter.glasslauncher.check;

/** Minimal second app for repeatable switches without logging in or starting playback. */
public class ReturnProbeActivity extends android.app.Activity {
    @Override public void onCreate(android.os.Bundle state) {
        super.onCreate(state);
        android.widget.TextView text = new android.widget.TextView(this);
        text.setText("Checking launcher app switching");
        text.setGravity(android.view.Gravity.CENTER);
        text.setTextColor(android.graphics.Color.WHITE);
        text.setBackgroundColor(android.graphics.Color.rgb(18, 22, 28));
        setContentView(text);
    }
}
