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
 * Keeps the Direct Touch region on the iOS screen while it is shown: the panel's bounds
 * on screen, without the controls drawn over it (the floating button, the iPad zoom button),
 * which stay with the screen reader. The region is empty while the window has no focus
 * (a dialog, the notification shade), in picture-in-picture, during boot, and when the
 * Direct Touch setting is off.
 *
 * The region goes to SandFly's Direct Touch API while SandFly is the screen reader
 * (SandFlyDirectTouch), and to DirectTouchService otherwise.
 */
final class DirectTouch {
    private final Activity activity;
    private final PanelView panel;
    private final SharedPreferences prefs;
    private boolean active;
    private final ViewTreeObserver.OnGlobalLayoutListener layout = this::update;
    private final SharedPreferences.OnSharedPreferenceChangeListener changed = (p, key) -> {
        if (ScreenReader.DIRECT_TOUCH.equals(key) || IosKeyboard.ENABLED.equals(key)) update();
    };
    private final int[] at = new int[2];
    private final Rect r = new Rect();
    private final SandFlyDirectTouch sandFly;
    private final SandFlyKeyboardInput sandFlyKeys;  // keys to iOS (IosKeyboard) while the region is
    private boolean regionOn;  // the last region was not empty

    DirectTouch(Activity activity, PanelView panel) {
        this.activity = activity;
        this.panel = panel;
        prefs = ScreenReader.prefs(activity);
        sandFly = new SandFlyDirectTouch(activity, this::update);
        sandFlyKeys = new SandFlyKeyboardInput(activity, this::update);
    }

    /** Connects to SandFly while the activity is started (onStart to onStop). */
    void setStarted(boolean started) {
        if (started) {
            sandFly.bind();
            sandFlyKeys.bind();
        } else {
            sandFly.unbind();
            sandFlyKeys.unbind();
        }
    }

    /** True when touches can go to iOS: SandFly's API or DirectTouchService is connected. */
    boolean available() {
        return sandFly.connected() || DirectTouchService.connected();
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
        boolean front = active && !activity.isInPictureInPictureMode() && panel.isShown() && panel.showsIos();
        sandFlyKeys.take(front && IosKeyboard.enabled(activity));
        if (front && ScreenReader.directTouchWanted(activity)) {
            panel.getLocationOnScreen(at);
            region.set(at[0], at[1], at[0] + panel.getWidth(), at[1] + panel.getHeight());
            View content = activity.findViewById(android.R.id.content);
            if (content != null) exclude(content, region);
        }
        boolean on = !region.isEmpty();
        if (on != regionOn && !sandFly.connected() && DirectTouchService.connected()) {
            // SandFly announces its own changes; for the service, a tick marks them.
            panel.performHapticFeedback(on ? android.view.HapticFeedbackConstants.CONFIRM
                    : android.view.HapticFeedbackConstants.REJECT);
        }
        regionOn = on;
        if (sandFly.connected()) {
            sandFly.send(rects(region));
            DirectTouchService.setRegion(display, new Region());
        } else {
            DirectTouchService.setRegion(display, region);
        }
    }

    /** The region as screen rectangles, at most SandFlyDirectTouch.MAX_AREAS. */
    private static Rect[] rects(Region region) {
        java.util.List<Rect> out = new java.util.ArrayList<>();
        android.graphics.RegionIterator it = new android.graphics.RegionIterator(region);
        Rect next = new Rect();
        while (out.size() < SandFlyDirectTouch.MAX_AREAS && it.next(next)) out.add(new Rect(next));
        return out.toArray(new Rect[0]);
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
                || ScreenReader.directTouchEnabled(a) || SandFlyDirectTouch.enabled(a)
                || android.os.Build.VERSION.SDK_INT < 30) return;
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
