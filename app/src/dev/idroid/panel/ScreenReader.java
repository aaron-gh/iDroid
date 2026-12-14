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
    /** The Direct Touch notice in MainActivity is not shown again. */
    static final String NOTICE_DISMISSED = "direct-touch-notice-dismissed";

    private ScreenReader() { }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE);
    }

    /** True when explore by touch is on or a service with spoken feedback is enabled. */
    static boolean on(Context c) {
        AccessibilityManager am = c.getSystemService(AccessibilityManager.class);
        if (am == null || !am.isEnabled()) return false;
        if (am.isTouchExplorationEnabled()) return true;
        return !am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN).isEmpty();
    }

    /** The value for `fwprep locale -voiceover`, or null to leave iOS's setting unchanged. */
    static String voiceOver(Context c) {
        if (!prefs(c).getBoolean(VOICEOVER, true)) return null;
        return on(c) ? "yes" : "no";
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
