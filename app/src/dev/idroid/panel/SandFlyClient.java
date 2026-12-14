// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

/**
 * A connection to one of SandFly's app APIs (io.github.aaron_gh.sandfly; docs/direct-touch-api.md
 * and docs/keyboard-input-api.md in its source). The interfaces are oneway; their proxies are
 * written by hand because the app builds without the AIDL compiler. Each request replaces the
 * one before and is sent again when SandFly reconnects.
 */
class SandFlyClient {
    private static final String TAG = "iDroid";
    static final String PACKAGE = "io.github.aaron_gh.sandfly";
    /** SandFly keeps an app's requests for as long as this binder lives: the app's process. */
    private static final IBinder CLIENT = new Binder();

    /** Writes a call's arguments after the interface token and the client binder. */
    interface Args {
        void write(Parcel p);
    }

    private final Context context;
    private final String action, descriptor, legacyAction, legacyDescriptor;
    private final Runnable onChange;
    private String boundDescriptor;
    private IBinder service;   // main thread
    private boolean bound;
    private int lastCode = -1; // main thread: the last request
    private Args lastArgs;
    private Object lastKey;    // what the last request asked for, to skip repeats
    private boolean sent;      // the last request was sent on this connection

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = binder;
            sent = false;
            if (lastCode >= 0) transact(lastCode, lastArgs);
            onChange.run();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
            sent = false;
            onChange.run();
        }
    };

    /** legacyAction and legacyDescriptor: the names of SandFly 0.7 and earlier, or null. */
    SandFlyClient(Context context, String action, String descriptor, String legacyAction, String legacyDescriptor,
                  Runnable onChange) {
        this.context = context.getApplicationContext();
        this.action = action;
        this.descriptor = descriptor;
        this.legacyAction = legacyAction;
        this.legacyDescriptor = legacyDescriptor;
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
        bound = tryBind(action);
        boundDescriptor = descriptor;
        if (!bound && legacyAction != null) {
            bound = tryBind(legacyAction);
            boundDescriptor = legacyDescriptor;
        }
    }

    private boolean tryBind(String a) {
        boolean ok;
        try {
            ok = context.bindService(new Intent(a).setPackage(PACKAGE), connection, Context.BIND_AUTO_CREATE);
        } catch (SecurityException e) {
            Log.w(TAG, "SandFly " + a + ": no permission", e);
            ok = false;
        }
        if (!ok) {
            try {
                context.unbindService(connection);
            } catch (IllegalArgumentException ignored) {
                // not registered: bindService threw
            }
        }
        return ok;
    }

    /** Ends the connection after sending stopCode, so that the request does not outlive the activity. */
    void unbind(int stopCode) {
        if (!bound) return;
        request(stopCode, null, "stop");
        context.unbindService(connection);
        bound = false;
        service = null;
        sent = false;
        onChange.run();
    }

    boolean connected() {
        return service != null;
    }

    /** Sends a request unless it equals the last one sent (key: what it asks for). */
    void request(int code, Args args, Object key) {
        if (sent && code == lastCode && java.util.Objects.equals(key, lastKey)) return;
        lastCode = code;
        lastArgs = args;
        lastKey = key;
        sent = false;
        if (service != null) transact(code, args);
    }

    private void transact(int code, Args args) {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(boundDescriptor);
            data.writeStrongBinder(CLIENT);
            if (args != null) args.write(data);
            service.transact(IBinder.FIRST_CALL_TRANSACTION + code, data, null, IBinder.FLAG_ONEWAY);
            sent = true;
        } catch (RemoteException e) {
            Log.w(TAG, "SandFly request failed", e);
        } finally {
            data.recycle();
        }
    }
}
