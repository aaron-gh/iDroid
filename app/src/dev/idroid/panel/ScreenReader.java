// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.accessibility.AccessibilityManager;

/**
 * Android screen reader state, and the settings that depend on it: VoiceOver in iOS and
 * Direct Touch (DirectTouchService).
 */
final class ScreenReader {
    /** Turn on VoiceOver in iOS at the next boot while an Android screen reader is on. */
    static final String VOICEOVER = "voiceover-with-screen-reader";
    /** Route touches on the iOS screen to iOS while DirectTouchService is enabled. */
    static final String DIRECT_TOUCH = "direct-touch";
    /** Screen reader performance mode (performance()): on unless turned off. */
    static final String PERFORMANCE = "screen-reader-performance";
    /** Pin iDroid (screen pinning) while a screen reader is on: off unless turned on. */
    static final String PIN = "screen-reader-pin";
    /** Play iOS audio as accessibility audio while a screen reader is on. */
    static final String ACCESSIBILITY_AUDIO = "ios-accessibility-audio";
    /** The Direct Touch notice in MainActivity is not shown again. */
    static final String NOTICE_DISMISSED = "direct-touch-notice-dismissed";

    private ScreenReader() { }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE);
    }

    /**
     * True when explore by touch is on or SandFly is enabled (SandFly without explore by touch:
     * keyboard use). Other spoken-feedback services, such as Select to Speak, do not count.
     */
    static boolean on(Context c) {
        AccessibilityManager am = c.getSystemService(AccessibilityManager.class);
        if (am == null || !am.isEnabled()) return false;
        return am.isTouchExplorationEnabled() || SandFlyDirectTouch.enabled(c);
    }

    /** The value for `fwprep locale -voiceover`, or null to leave iOS's setting unchanged. */
    static String voiceOver(Context c) {
        if (!prefs(c).getBoolean(VOICEOVER, true)) return null;
        return on(c) ? "yes" : "no";
    }

    /**
     * True when iOS audio plays on Android's accessibility stream: VoiceOver speech then follows
     * the accessibility volume, as Android screen readers do, and so does every other iOS sound.
     */
    static boolean accessibilityAudio(Context c) {
        return prefs(c).getBoolean(ACCESSIBILITY_AUDIO, false) && on(c);
    }

    /**
     * True while a screen reader is on and performance mode is on (iPhone and iPad): iOS draws
     * at 60 Hz at most and at 2 pixels a point, with Reduce Motion and Reduce Transparency, so
     * that the processor time goes to VoiceOver. Read at each boot.
     */
    static boolean performance(Context c) {
        return prefs(c).getBoolean(PERFORMANCE, true) && Device.current(c).ios() && on(c);
    }

    static boolean pinWanted(Context c) {
        return prefs(c).getBoolean(PIN, false);
    }

    static boolean directTouchWanted(Context c) {
        return prefs(c).getBoolean(DIRECT_TOUCH, true);
    }

    /** True when DirectTouchService is enabled in Android's accessibility settings. */
    static boolean directTouchEnabled(Context c) {
        AccessibilityManager am = c.getSystemService(AccessibilityManager.class);
        if (am == null) return false;
        String self = c.getPackageName();
        for (AccessibilityServiceInfo i : am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
            if (i.getResolveInfo() != null && i.getResolveInfo().serviceInfo != null
                    && self.equals(i.getResolveInfo().serviceInfo.packageName)
                    && DirectTouchService.class.getName().equals(i.getResolveInfo().serviceInfo.name)) {
                return true;
            }
        }
        return false;
    }
}
