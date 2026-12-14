// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.graphics.Region;
import android.os.Build;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;

/**
 * Direct Touch: while an Android screen reader has explore by touch on, touches inside the
 * region DirectTouch sets go to the app as ordinary touches (Android 11 and later), so iOS
 * and VoiceOver receive them. Outside the region the screen reader works as usual.
 *
 * The service runs in the app's process and has no access to window content or events.
 */
public final class DirectTouchService extends AccessibilityService {
    private static DirectTouchService current;  // main thread
    private static Region region = new Region();  // main thread: the last region requested
    private static int displayId = Display.DEFAULT_DISPLAY;
    private static Runnable onChange;  // main thread

    /** Sets the region, in screen coordinates of the display; an empty region turns Direct Touch off. */
    static void setRegion(int display, Region r) {
        if (r.equals(region) && display == displayId) return;
        if (current != null && display != displayId) current.apply(displayId, new Region());
        region = new Region(r);
        displayId = display;
        if (current != null) current.apply(displayId, region);
    }

    static boolean connected() {
        return current != null;
    }

    /** Called on the main thread when the service connects or disconnects. */
    static void onChange(Runnable r) {
        onChange = r;
    }

    private void apply(int display, Region r) {
        if (Build.VERSION.SDK_INT < 30) return;
        setTouchExplorationPassthroughRegion(display, r);
        setGestureDetectionPassthroughRegion(display, r);
    }

    @Override
    protected void onServiceConnected() {
        current = this;
        apply(displayId, region);
        if (onChange != null) onChange.run();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (current == this) {
            apply(displayId, new Region());
            current = null;
            if (onChange != null) onChange.run();
        }
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (current == this) current = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) { }

    @Override
    public void onInterrupt() { }
}
