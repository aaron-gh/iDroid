// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;

/**
 * Screen reader actions on the iOS screen while iOS is shown: Home, App Switcher, the side
 * button, Control Center, Notification Center, quick actions, Direct Touch and Settings. They
 * are in the screen reader's actions menu and keyboard commands, and work while Direct Touch
 * sends touches on the iOS screen to iOS.
 */
final class PanelActions extends View.AccessibilityDelegate {
    private final MainActivity activity;
    private final PanelView panel;
    private final GuestQuickActions quick;  // null where there are none

    PanelActions(MainActivity activity, PanelView panel, GuestQuickActions quick) {
        this.activity = activity;
        this.panel = panel;
        this.quick = quick;
    }

    private void add(AccessibilityNodeInfo info, int id, int label) {
        info.addAction(new AccessibilityAction(id, activity.getString(label)));
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(host, info);
        if (!panel.showsIos()) return;
        add(info, R.id.access_home_action, R.string.access_home);
        add(info, R.id.access_app_switcher, R.string.nav_switcher);
        add(info, R.id.access_side_button_action, R.string.access_side_button);
        add(info, R.id.access_side_button_hold, R.string.access_side_button_hold);
        add(info, R.id.access_accessibility_shortcut, R.string.access_accessibility_shortcut);
        add(info, R.id.access_control_center, R.string.nav_control);
        add(info, R.id.access_notification_center_action, R.string.access_notification_center);
        if (quick != null) add(info, R.id.access_quick_actions, R.string.nav_title);
        if (activity.directTouchAvailable()) {
            add(info, R.id.access_direct_touch, ScreenReader.directTouchWanted(activity)
                    ? R.string.nav_direct_touch_off : R.string.nav_direct_touch_on);
        }
        add(info, R.id.access_settings, R.string.settings_title);
        if (activity.isScreenPinned()) add(info, R.id.access_leave, R.string.access_leave);
    }

    @Override
    public boolean performAccessibilityAction(View host, int action, Bundle args) {
        if (action == R.id.access_home_action) panel.home();
        else if (action == R.id.access_app_switcher) panel.appSwitcher();
        else if (action == R.id.access_side_button_action) panel.sideButton(1, 0);
        else if (action == R.id.access_side_button_hold) panel.sideButton(1, 1500);
        else if (action == R.id.access_accessibility_shortcut) panel.sideButton(3, 0);
        else if (action == R.id.access_control_center) guest('C');
        else if (action == R.id.access_notification_center_action) guest('N');
        else if (action == R.id.access_quick_actions && quick != null) quick.show();
        else if (action == R.id.access_direct_touch) toggleDirectTouch(activity, panel);
        else if (action == R.id.access_leave) activity.leave();
        else if (action == R.id.access_settings) {
            activity.unpinIfPinned();  // a pinned task opens no other
            activity.startActivity(new Intent(activity, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } else return super.performAccessibilityAction(host, action, args);
        return true;
    }

    private void guest(char command) {
        if (!Installer.quickAction(activity, (byte) command)) {
            panel.announceForAccessibility(activity.getString(R.string.nav_unavailable));
        }
    }

    /** Turns the Direct Touch setting over and announces the new state. */
    static void toggleDirectTouch(android.content.Context c, View announcer) {
        boolean on = ScreenReader.directTouchWanted(c);
        ScreenReader.prefs(c).edit().putBoolean(ScreenReader.DIRECT_TOUCH, !on).apply();
        announcer.announceForAccessibility(c.getString(on ? R.string.nav_direct_touch_now_off
                : R.string.nav_direct_touch_now_on));
    }
}
