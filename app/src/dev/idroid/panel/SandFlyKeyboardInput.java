// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;

/**
 * SandFly's keyboard input API (IKeyboardInput: requestAllKeys, requestKeys, stop, reset,
 * setState; SandFly 0.9 and later): SandFly leaves every key but the volume keys to iDroid
 * while iOS is shown and the hardware keyboard setting is on (IosKeyboard), so that VoiceOver
 * keyboard commands reach iOS.
 */
final class SandFlyKeyboardInput {
    private static final int REQUEST_ALL_KEYS = 0, STOP = 2;
    private final SandFlyClient client;

    SandFlyKeyboardInput(Context context, Runnable onChange) {
        client = new SandFlyClient(context,
                "io.github.aaron_gh.sandfly.action.KEYBOARD_INPUT", "io.github.aaron_gh.sandfly.keyboardinput.IKeyboardInput",
                null, null, onChange);
    }

    void bind() {
        client.bind();
    }

    void unbind() {
        client.unbind(STOP);
    }

    boolean connected() {
        return client.connected();
    }

    /** Takes every key from SandFly while iDroid is in front, or gives them back. */
    void take(boolean all) {
        if (all) client.request(REQUEST_ALL_KEYS, p -> p.writeInt(0), "all");
        else client.request(STOP, null, "stop");
    }
}
