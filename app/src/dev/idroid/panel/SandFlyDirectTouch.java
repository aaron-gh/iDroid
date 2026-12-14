// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Rect;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

/**
 * Client of SandFly's Direct Touch API (io.github.aaron_gh.sandfly, docs/direct-touch-api.md
 * in its source): requests direct touch on areas of the screen while iDroid is in front, so
 * that SandFly passes touches there to the app instead of exploring by touch.
 *
 * The proxy is written by hand because the app builds without the AIDL compiler. It follows
 * fyi.quin.backtalk.directtouch.IDirectTouch: a oneway interface whose methods, in this order,
 * are requestScreen, requestAreas, stop, reset and setState.
 */
final class SandFlyDirectTouch {
    private static final String TAG = "iDroid";
    static final String PACKAGE = "io.github.aaron_gh.sandfly";
    private static final String ACTION = "fyi.quin.backtalk.action.DIRECT_TOUCH";
    private static final String DESCRIPTOR = "fyi.quin.backtalk.directtouch.IDirectTouch";
    private static final int REQUEST_AREAS = IBinder.FIRST_CALL_TRANSACTION + 1;
    private static final int STOP = IBinder.FIRST_CALL_TRANSACTION + 2;
    /** SandFly keeps a request for as long as this binder lives: the app's process. */
    private static final IBinder CLIENT = new Binder();
    /** SandFly reads at most this many rectangles a request. */
    static final int MAX_AREAS = 32;

    private final Context context;
    private final Runnable onChange;
    private IBinder service;  // main thread
    private boolean bound;
    private Rect[] last;      // main thread: the last request, null for stop
    private boolean sent;     // main thread: last has been sent on this connection

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = binder;
            sent = false;
            send(last);
            onChange.run();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
            sent = false;
            onChange.run();
        }
    };

    /** onChange runs on the main thread when the connection to SandFly starts or ends. */
    SandFlyDirectTouch(Context context, Runnable onChange) {
        this.context = context.getApplicationContext();
        this.onChange = onChange;
    }

    /** True when SandFly is enabled as an accessibility service. */
    static boolean enabled(Context c) {
        String services = android.provider.Settings.Secure.getString(c.getContentResolver(),
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return services != null && services.contains(PACKAGE + "/");
    }

    void bind() {
        if (bound || !enabled(context)) return;
        try {
            bound = context.bindService(new Intent(ACTION).setPackage(PACKAGE), connection, Context.BIND_AUTO_CREATE);
        } catch (SecurityException e) {
            Log.w(TAG, "SandFly Direct Touch: no permission", e);
            bound = false;
        }
        if (!bound) {
            try {
                context.unbindService(connection);
            } catch (IllegalArgumentException ignored) {
                // not registered: bindService threw
            }
        }
    }

    void unbind() {
        if (!bound) return;
        send(null);
        context.unbindService(connection);
        bound = false;
        service = null;
        sent = false;
        onChange.run();
    }

    boolean connected() {
        return service != null;
    }

    /** Requests direct touch on these screen rectangles; null or none: stop. */
    void send(Rect[] areas) {
        if (areas != null && areas.length == 0) areas = null;
        if (sent && java.util.Arrays.equals(areas, last)) return;
        last = areas;
        sent = false;
        if (service == null) return;
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeStrongBinder(CLIENT);
            if (areas == null) {
                service.transact(STOP, data, null, IBinder.FLAG_ONEWAY);
            } else {
                data.writeTypedArray(areas, 0);
                data.writeStringArray(new String[0]);
                service.transact(REQUEST_AREAS, data, null, IBinder.FLAG_ONEWAY);
            }
            sent = true;
        } catch (RemoteException e) {
            Log.w(TAG, "SandFly Direct Touch: request failed", e);
        } finally {
            data.recycle();
        }
    }
}
