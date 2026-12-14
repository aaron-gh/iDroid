// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.graphics.Region;
import android.provider.Settings;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;

/**
 * Keeps DirectTouchService's region on the iOS screen while it is shown: the panel's bounds
 * on screen, without the controls drawn over it (the floating button, the iPad zoom button),
 * which stay with the screen reader. The region is empty while the window has no focus
 * (a dialog, the notification shade), in picture-in-picture, during boot, and when the
 * Direct Touch setting is off.
 */
final class DirectTouch {
    private final Activity activity;
    private final PanelView panel;
    private final SharedPreferences prefs;
    private boolean active;
    private final ViewTreeObserver.OnGlobalLayoutListener layout = this::update;
    private final SharedPreferences.OnSharedPreferenceChangeListener changed = (p, key) -> {
        if (ScreenReader.DIRECT_TOUCH.equals(key)) update();
    };
    private final int[] at = new int[2];
    private final Rect r = new Rect();

    DirectTouch(Activity activity, PanelView panel) {
        this.activity = activity;
        this.panel = panel;
        prefs = ScreenReader.prefs(activity);
    }

    /** Resumed with window focus: the region follows the panel. */
    void setActive(boolean on) {
        if (on == active) {
            update();
            return;
        }
        active = on;
        View decor = activity.getWindow().getDecorView();
        if (on) {
            decor.getViewTreeObserver().addOnGlobalLayoutListener(layout);
            prefs.registerOnSharedPreferenceChangeListener(changed);
            DirectTouchService.onChange(this::update);
        } else {
            decor.getViewTreeObserver().removeOnGlobalLayoutListener(layout);
            prefs.unregisterOnSharedPreferenceChangeListener(changed);
            DirectTouchService.onChange(null);
        }
        update();
    }

    void update() {
        Display d = activity.getWindow().getDecorView().getDisplay();
        int display = d != null ? d.getDisplayId() : Display.DEFAULT_DISPLAY;
        Region region = new Region();
        if (active && !activity.isInPictureInPictureMode() && panel.isShown() && panel.showsIos()
                && ScreenReader.directTouchWanted(activity)) {
            panel.getLocationOnScreen(at);
            region.set(at[0], at[1], at[0] + panel.getWidth(), at[1] + panel.getHeight());
            View content = activity.findViewById(android.R.id.content);
            if (content != null) exclude(content, region);
        }
        DirectTouchService.setRegion(display, region);
    }

    /** Removes every shown control other than the panel from the region. */
    private void exclude(View v, Region region) {
        if (v == panel || !v.isShown()) return;
        if (v.isClickable() || v.isLongClickable()) {
            v.getLocationOnScreen(at);
            r.set(at[0], at[1], at[0] + v.getWidth(), at[1] + v.getHeight());
            region.op(r, Region.Op.DIFFERENCE);
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) exclude(g.getChildAt(i), region);
        }
    }

    /**
     * Shown once per process start while a screen reader is on and Direct Touch is unavailable:
     * without it, touches on the iOS screen go to the Android screen reader.
     */
    private static boolean noticeShown;

    static void notice(Activity a) {
        if (noticeShown || !ScreenReader.on(a) || !ScreenReader.directTouchWanted(a)
                || ScreenReader.directTouchEnabled(a) || android.os.Build.VERSION.SDK_INT < 30) return;
        SharedPreferences prefs = ScreenReader.prefs(a);
        if (prefs.getBoolean(ScreenReader.NOTICE_DISMISSED, false)) return;
        noticeShown = true;
        new AlertDialog.Builder(a, R.style.Idroid_Dialog)
                .setTitle(R.string.direct_touch_title)
                .setMessage(R.string.direct_touch_notice)
                .setPositiveButton(R.string.direct_touch_open_settings, (dialog, which) -> openSettings(a))
                .setNegativeButton(R.string.direct_touch_not_now, null)
                .setNeutralButton(R.string.direct_touch_dont_show,
                        (dialog, which) -> prefs.edit().putBoolean(ScreenReader.NOTICE_DISMISSED, true).apply())
                .show();
    }

    static void openSettings(Activity a) {
        try {
            a.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (android.content.ActivityNotFoundException e) {
            a.startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }
}
