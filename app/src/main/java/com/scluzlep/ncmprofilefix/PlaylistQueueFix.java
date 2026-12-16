package com.scluzlep.ncmprofilefix;

import android.content.Context;
import android.util.Log;
import android.util.Pair;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/** Preserve the already privilege-checked list when PlayEntrance resizes it. */
final class PlaylistQueueFix {
    private static final String TAG = "NCMProfileFix";
    private static final String PREFIX = "com.netease.cloudmusic.";
    private static final String VERSION = "8.10.50";
    // Confirmed by the v0.2.2 trace of a normal 1945-track playlist.
    private static final int PLAYLIST_SOURCE = 1;
    private static final int LIMIT = 1000;

    static void install(XposedModule module, ClassLoader cl) throws ReflectiveOperationException {
        Class<?> base = Class.forName(PREFIX + "module.player.s0.b", false, cl);
        Class<?> bundle = Class.forName(PREFIX + "module.player.s0.h", false, cl);
        Class<?> extra = Class.forName(PREFIX + "meta.virtual.PlayExtraInfo", false, cl);
        Class<?> together = Class.forName(PREFIX + "module.listentogether.b0", false, cl);
        Method resize = method(base, "e", List.class, int.class);
        Method prepare = method(base, "m0", Context.class);
        Method musics = method(bundle, "getMusics");
        Method source = method(bundle, "getPlayExtraInfo");
        Method sourceType = method(extra, "getSourceType");
        Method isTogether = method(together, "m");
        if (resize.getReturnType() != Pair.class
                || !java.lang.reflect.Modifier.isStatic(resize.getModifiers())
                || !List.class.isAssignableFrom(prepare.getReturnType())) {
            throw new NoSuchMethodException("Unexpected queue preparation signatures");
        }

        ThreadLocal<Boolean> ordinaryPlaylist = new ThreadLocal<>();

        // e() receives the result of the native a4() privilege check.
        // Keep the list and its start index intact; do not change a4(),
        // the A/B test configuration, or any shuffle implementation.
        module.hook(resize)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Log.i(TAG, "Trace > s0.b.e input=" + PlaylistTrace.describe(chain.getArg(0))
                            + " position=" + chain.getArg(1) + " eligible=" + ordinaryPlaylist.get());
                    if (Boolean.TRUE.equals(ordinaryPlaylist.get())
                            && chain.getArg(0) instanceof List<?>) {
                        List<?> checked = (List<?>) chain.getArg(0);
                        int position = (Integer) chain.getArg(1);
                        if (checked.size() > LIMIT && position >= 0 && position < checked.size()) {
                            Log.i(TAG, "Playlist queue resize: kept " + checked.size()
                                    + " tracks, position=" + position);
                            return new Pair<>(new ArrayList<>(checked), position);
                        }
                    }
                    Object result = chain.proceed();
                    Log.i(TAG, "Trace < s0.b.e result=" + PlaylistTrace.describe(result));
                    return result;
                });

        module.hook(prepare)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Boolean previous = ordinaryPlaylist.get();
                    boolean eligible = false;
                    int input = -1;
                    Object sourceValue = null;
                    String actualType = "null";
                    try {
                        Object self = chain.getThisObject();
                        Object arg = chain.getArg(0);
                        if (self != null) actualType = self.getClass().getName();
                        if (bundle.isInstance(self) && arg instanceof Context) {
                            Context context = (Context) arg;
                            Object info = source.invoke(self);
                            List<?> tracks = (List<?>) musics.invoke(self);
                            input = tracks == null ? -1 : tracks.size();
                            sourceValue = info == null ? null : sourceType.invoke(info);
                            if (info != null && tracks != null && tracks.size() > LIMIT
                                    && Integer.valueOf(PLAYLIST_SOURCE).equals(sourceValue)
                                    && insidePlaylistPlayback()
                                    && VERSION.equals(context.getPackageManager()
                                            .getPackageInfo(context.getPackageName(), 0).versionName)
                                    && !Boolean.TRUE.equals(isTogether.invoke(null))) {
                                eligible = true;
                                input = tracks.size();
                            }
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "Queue preparation scope check failed; original behavior retained", e);
                    }

                    Log.i(TAG, "Trace > s0.b.m0 type=" + actualType + " input=" + input
                            + " source=" + (sourceValue instanceof Integer ? sourceValue : "unknown")
                            + " eligible=" + eligible);
                    ordinaryPlaylist.set(eligible);
                    try {
                        Object result = chain.proceed();
                        Log.i(TAG, "Trace < s0.b.m0 input=" + input + " result="
                                + PlaylistTrace.describe(result) + " eligible=" + eligible);
                        return result;
                    } finally {
                        if (previous == null) ordinaryPlaylist.remove();
                        else ordinaryPlaylist.set(previous);
                    }
                });
        Log.i(TAG, "Installed playlist queue resize hook (8.10.50 only)");
    }

    private static boolean insidePlaylistPlayback() {
        for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
            if ((PREFIX + "module.playlist.helper.q").equals(frame.getClassName())
                    && "I".equals(frame.getMethodName())) return true;
        }
        return false;
    }

    /**
     * The AI-playlist experiment also caps two AIDL getters at 1000.
     * Observe their native sizes without changing IPC payloads or A/B behavior.
     */
    static void installServiceDiagnostics(XposedModule module, ClassLoader cl)
            throws ReflectiveOperationException {
        Class<?> service = Class.forName(PREFIX + "service.PlayService", false, cl);
        Class<?> stub = Class.forName(PREFIX + "service.PlayService$1", false, cl);
        observe(module, method(service, "access$600"),
                method(stub, "getDisplayPlayingMusicList"), "display");
        observe(module, method(service, "access$700"),
                method(stub, "getPlayingMusicList"), "playing");
        Log.i(TAG, "Installed playlist service diagnostics");
    }

    private static void observe(XposedModule module, Method inner, Method exposed, String name) {
        ThreadLocal<int[]> observation = new ThreadLocal<>();
        AtomicInteger lastInner = new AtomicInteger(-1);
        AtomicInteger lastOuter = new AtomicInteger(-1);
        module.hook(inner)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    int[] value = observation.get();
                    if (value != null && result instanceof List<?>) {
                        value[0] = ((List<?>) result).size();
                    }
                    return result;
                });
        module.hook(exposed)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    int[] previous = observation.get();
                    int[] value = {-1};
                    observation.set(value);
                    try {
                        Object result = chain.proceed();
                        if (result instanceof List<?>) {
                            int outer = ((List<?>) result).size();
                            if (value[0] >= 0 || outer >= LIMIT) {
                                int oldInner = lastInner.getAndSet(value[0]);
                                int oldOuter = lastOuter.getAndSet(outer);
                                if (oldInner != value[0] || oldOuter != outer) {
                                    Log.i(TAG, "Playlist service " + name + ": "
                                            + value[0] + " -> " + outer);
                                }
                            }
                        }
                        return result;
                    } finally {
                        if (previous == null) observation.remove();
                        else observation.set(previous);
                    }
                });
    }

    private static Method method(Class<?> type, String name, Class<?>... args)
            throws NoSuchMethodException {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(name, args);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                // Search inherited bundle accessors.
            }
        }
        throw new NoSuchMethodException(type.getName() + "." + name);
    }
}
