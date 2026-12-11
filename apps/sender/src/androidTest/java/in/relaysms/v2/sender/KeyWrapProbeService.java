package in.relaysms.v2.sender;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import dalvik.system.PathClassLoader;
import java.lang.reflect.Method;

/**
 * Plain-Java secondary-process service for androidTest only.
 * Chains test APK classes onto the sender APK's ClassLoader to test real process death on KeyWrapper.
 */
public final class KeyWrapProbeService extends Service {
    public static final int TX_GENERATE = 1;
    public static final int TX_UNWRAP_AND_VERIFY = 2;
    public static final int TX_KILL_SELF = 3;
    public static final int TX_CLEANUP = 4;

    private volatile Method workerHandle;

    private Method resolveWorker() throws Exception {
        Method cached = workerHandle;
        if (cached != null) return cached;
        Context hostCtx = createPackageContext(
            "in.relaysms.v2.sender",
            Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY
        );
        ClassLoader hostCl = hostCtx.getClassLoader();
        String hostLibs = hostCtx.getApplicationInfo().nativeLibraryDir;
        PathClassLoader combined = new PathClassLoader(getPackageCodePath(), hostLibs, hostCl);
        Class<?> workerCls = combined.loadClass("in.relaysms.v2.sender.ProbeWorker");
        Method m = workerCls.getMethod("handle", Context.class, int.class, Bundle.class);
        workerHandle = m;
        return m;
    }

    private void enforceSameInstrumentationOrigin() {
        int callerUid = Binder.getCallingUid();
        try {
            int hostUid = getPackageManager().getPackageUid("in.relaysms.v2.sender", 0);
            if (callerUid != hostUid && callerUid != Process.myUid()) {
                throw new SecurityException("Unauthorized probe caller UID=" + callerUid);
            }
        } catch (SecurityException se) {
            throw se;
        } catch (Exception e) {
            throw new SecurityException("Failed to verify caller UID", e);
        }
    }

    private final Binder binder = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
            throws android.os.RemoteException {
            enforceSameInstrumentationOrigin();
            if (code == TX_KILL_SELF) {
                if (reply != null) reply.writeNoException();
                new Handler(Looper.getMainLooper()).postDelayed(
                    () -> Process.killProcess(Process.myPid()),
                    50L
                );
                return true;
            }
            if (code == TX_GENERATE || code == TX_UNWRAP_AND_VERIFY || code == TX_CLEANUP) {
                try {
                    Bundle args = data.readBundle(getClassLoader());
                    Method m = resolveWorker();
                    Bundle out = (Bundle) m.invoke(null, getApplicationContext(), code, args);
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeBundle(out);
                    }
                    return true;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
            return super.onTransact(code, data, reply, flags);
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }
}
