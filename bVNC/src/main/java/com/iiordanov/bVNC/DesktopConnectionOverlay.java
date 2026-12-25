package com.iiordanov.bVNC;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.undatech.remoteClientUi.R;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

/** One modal surface per desktop. The canvas stays attached and keeps its last frame. */
final class DesktopConnectionOverlay extends FrameLayout {
    private final Activity activity;
    private final ViewGroup desktop;
    private final ScrollView panel;
    private final ProgressBar spinner;
    private final TextView title, status;
    private final Button connectButton, closeButton;
    private Runnable connectAction, closeAction;
    private View previousFocus;
    private int previousAccessibility, previousFocusability;

    DesktopConnectionOverlay(Activity activity) {
        super(activity);
        this.activity = activity;
        desktop = activity.findViewById(R.id.canvasLayout);
        setVisibility(GONE);
        setClickable(true);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setBackgroundColor(0x80050A12);
        setPadding(dp(16), dp(12), dp(16), dp(12));
        ViewCompat.setOnApplyWindowInsetsListener(this, (view, insets) -> {
            Insets safe = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout() | WindowInsetsCompat.Type.ime());
            setPadding(safe.left + dp(16), safe.top + dp(12), safe.right + dp(16), safe.bottom + dp(12));
            return insets;
        });

        // The entire panel can scroll in narrow split-screen windows and with large system fonts.
        panel = new ScrollView(activity) {
            @Override protected void onMeasure(int width, int height) {
                int limit = Math.min(MeasureSpec.getSize(width), dp(360));
                super.onMeasure(MeasureSpec.makeMeasureSpec(limit, MeasureSpec.EXACTLY), height);
            }
        };
        panel.setClipToOutline(true);
        panel.setElevation(dp(8));
        addView(panel, new LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER));
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(20), dp(20), dp(16));
        panel.addView(body, MATCH_PARENT, WRAP_CONTENT);

        title = new TextView(activity);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setTextSize(20);
        title.setPadding(0, 0, 0, dp(8));
        ViewCompat.setAccessibilityHeading(title, true);
        body.addView(title, MATCH_PARENT, WRAP_CONTENT);

        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, 0, 0, dp(16));
        body.addView(row, MATCH_PARENT, WRAP_CONTENT);
        spinner = new ProgressBar(activity, null, android.R.attr.progressBarStyleSmall);
        spinner.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams progress = new LinearLayout.LayoutParams(dp(26), dp(26));
        progress.setMarginEnd(dp(16));
        row.addView(spinner, progress);
        status = new TextView(activity);
        status.setTextSize(16);
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setMinLines(2);
        row.addView(status, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));

        connectButton = button();
        closeButton = button();
        connectButton.setOnClickListener(v -> runAction(connectAction));
        closeButton.setOnClickListener(v -> runAction(closeAction));
        LinearLayout.LayoutParams primary = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        primary.bottomMargin = dp(8);
        body.addView(connectButton, primary);
        body.addView(closeButton, MATCH_PARENT, WRAP_CONTENT);
        updateTheme();
        activity.addContentView(this, new LayoutParams(MATCH_PARENT, MATCH_PARENT));
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private Button button() {
        Button button = new Button(activity, null, android.R.attr.borderlessButtonStyle);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setMinHeight(dp(48));
        button.setPadding(dp(12), dp(8), dp(12), dp(8));
        return button;
    }

    private GradientDrawable rounded(int fill, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private void style(Button button, int text, int fill) {
        button.setTextColor(text);
        ColorStateList ripple = ColorStateList.valueOf(ColorUtils.setAlphaComponent(text, 0x30));
        button.setBackground(new RippleDrawable(ripple, rounded(fill, 12), null));
    }

    private void updateTheme() {
        int surface = ContextCompat.getColor(activity, R.color.fold_surface);
        int text = ContextCompat.getColor(activity, R.color.fold_text);
        int accent = ContextCompat.getColor(activity, R.color.fold_accent);
        panel.setBackground(rounded(surface, 20));
        title.setTextColor(text);
        title.setText(R.string.fold_recovery_question);
        status.setTextColor(text);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(accent));
        style(connectButton, surface, accent);
        style(closeButton, text, ContextCompat.getColor(activity, R.color.fold_background));
        connectButton.setText(R.string.fold_recovery_connect);
        closeButton.setText(connectButton.getVisibility() == VISIBLE ? R.string.fold_recovery_close : android.R.string.cancel);
    }

    @Override protected void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        updateTheme();
    }

    void show(CharSequence message, Runnable cancel) {
        display(message, null, cancel);
    }

    void manual(CharSequence reason, Runnable connect, Runnable close) {
        display(reason, connect, close);
    }

    private void display(CharSequence message, Runnable connect, Runnable close) {
        if (getParent() == null || activity.isFinishing() || activity.isDestroyed()) return;
        boolean manual = connect != null;
        boolean changed = manual != (connectButton.getVisibility() == VISIBLE);
        connectAction = connect;
        closeAction = close;
        if (!TextUtils.equals(status.getText(), message)) status.setText(message);
        if (isShowing() && !changed) return;

        cancelPendingInputEvents();
        title.setVisibility(manual ? VISIBLE : GONE);
        spinner.setVisibility(manual ? GONE : VISIBLE);
        connectButton.setVisibility(manual ? VISIBLE : GONE);
        closeButton.setText(manual ? R.string.fold_recovery_close : android.R.string.cancel);
        if (!isShowing()) {
            if (desktop != null) {
                previousFocus = desktop.findFocus();
                previousFocusability = desktop.getDescendantFocusability();
                previousAccessibility = desktop.getImportantForAccessibility();
                desktop.setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
                desktop.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            }
            setVisibility(VISIBLE);
            ViewCompat.requestApplyInsets(this);
        }
        ViewCompat.setAccessibilityPaneTitle(this, manual ? title.getText() : getResources().getText(R.string.fold_connection_title));
        closeButton.requestFocus();
        panel.scrollTo(0, 0);
    }

    private void runAction(Runnable action) {
        if (!isShowing() || action == null || activity.isFinishing() || activity.isDestroyed()) return;
        closeAction = connectAction = null;
        action.run();
    }

    boolean isShowing() {
        return getVisibility() == VISIBLE;
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        // Let the panel scroll, but keep unhandled mouse and stylus input off the remote desktop.
        super.dispatchGenericMotionEvent(event);
        return true;
    }

    void hide() {
        if (!isShowing()) return;
        cancelPendingInputEvents();
        closeAction = connectAction = null;
        setVisibility(GONE);
        if (desktop != null) {
            desktop.setImportantForAccessibility(previousAccessibility);
            desktop.setDescendantFocusability(previousFocusability);
        }
        if (previousFocus != null && !activity.isFinishing()) previousFocus.requestFocus();
        previousFocus = null;
    }

    void destroy() {
        hide();
        if (getParent() instanceof ViewGroup parent) parent.removeView(this);
    }
}
