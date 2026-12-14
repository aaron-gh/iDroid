// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.view.InputDevice;
import android.view.KeyEvent;

/**
 * A hardware keyboard's keys as HID keyboard usages (page 0x07) to iOS on the iPhone and
 * iPad, while iOS is shown and the setting is on. Repeats are not sent: iOS repeats held
 * keys itself. Keys still down when the window loses focus are released.
 */
final class IosKeyboard {
    static final String ENABLED = "ios-hardware-keyboard";

    /** On when set; by default while a screen reader is on. */
    static boolean enabled(Context c) {
        return ScreenReader.prefs(c).getBoolean(ENABLED, ScreenReader.on(c));
    }

    private final Context context;
    private final PanelView panel;
    private final java.util.Set<Integer> down = new java.util.HashSet<>();  // main thread: HID usages held

    IosKeyboard(Context c, PanelView panel) {
        context = c.getApplicationContext();
        this.panel = panel;
    }

    /** Sends the key to iOS; false leaves it to Android. */
    boolean handle(KeyEvent e, PanelLink link) {
        if (link == null || !enabled(context)) return false;
        int code = e.getKeyCode();
        if (KeyEvent.isMediaSessionKey(code) || code == KeyEvent.KEYCODE_VOLUME_UP
                || code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_MUTE
                || code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_HOME
                || code == KeyEvent.KEYCODE_POWER || code == KeyEvent.KEYCODE_HEADSETHOOK) {
            return false;
        }
        InputDevice d = e.getDevice();
        if (d == null || d.isVirtual() || (e.getSource() & InputDevice.SOURCE_KEYBOARD) != InputDevice.SOURCE_KEYBOARD) {
            return false;
        }
        int usage = MacKeyMap.androidKeyCodeToHid(code);
        if (usage == 0) usage = MacKeyMap.scanCodeToHid(e.getScanCode());
        if (usage == 0) return false;
        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            if (!panel.showsIos()) return false;
            if (e.getRepeatCount() == 0 && down.add(usage)) link.hidKey(PanelLink.PAGE_KEYBOARD, usage, true);
            return true;
        }
        if (e.getAction() == KeyEvent.ACTION_UP) {
            if (down.remove(usage)) link.hidKey(PanelLink.PAGE_KEYBOARD, usage, false);
            else return panel.showsIos();
            return true;
        }
        return panel.showsIos();
    }

    /** Releases every key still held (focus lost, pause). */
    void releaseAll(PanelLink link) {
        if (link != null) {
            for (int usage : down) link.hidKey(PanelLink.PAGE_KEYBOARD, usage, false);
        }
        down.clear();
    }
}
