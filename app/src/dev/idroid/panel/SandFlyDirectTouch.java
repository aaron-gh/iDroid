// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.graphics.Rect;

/**
 * SandFly's Direct Touch API (IDirectTouch: requestScreen, requestAreas, stop, reset,
 * setState): direct touch on areas of the screen while iDroid is in front, so that SandFly
 * passes touches there to the app instead of exploring by touch.
 */
final class SandFlyDirectTouch {
    private static final int REQUEST_AREAS = 1, STOP = 2;
    /** SandFly reads at most this many rectangles a request. */
    static final int MAX_AREAS = 32;
    private final SandFlyClient client;

    SandFlyDirectTouch(Context context, Runnable onChange) {
        client = new SandFlyClient(context,
                "io.github.aaron_gh.sandfly.action.DIRECT_TOUCH", "io.github.aaron_gh.sandfly.directtouch.IDirectTouch",
                "fyi.quin.backtalk.action.DIRECT_TOUCH", "fyi.quin.backtalk.directtouch.IDirectTouch", onChange);
    }

    static boolean enabled(Context c) {
        return SandFlyClient.enabled(c);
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

    /** Requests direct touch on these screen rectangles; null or none: stop. */
    void send(Rect[] areas) {
        if (areas == null || areas.length == 0) {
            client.request(STOP, null, "stop");
            return;
        }
        final Rect[] a = areas;
        client.request(REQUEST_AREAS, p -> {
            p.writeTypedArray(a, 0);
            p.writeStringArray(new String[0]);
        }, java.util.Arrays.asList(a));
    }
}
