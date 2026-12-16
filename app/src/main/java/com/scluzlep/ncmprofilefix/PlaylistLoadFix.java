package com.scluzlep.ncmprofilefix;

import android.app.Activity;
import android.app.ProgressDialog;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.widget.Toast;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.List;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/** Preload an ordinary music playlist before the original Play All action. */
final class PlaylistLoadFix {
    private static final String TAG = "NCMProfileFix";
    private static final String PREFIX = "com.netease.cloudmusic.";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Class<?> normalHelper;
    private final Method playAll, playlist, helper, loadAll, musicCount, musicList,
            videoPlaylist, together, fragmentMusicList, activity, view, resumed,
            adapter, updateAdapter, refresh, loadedAll, myPlaylist;
    private final Field loading;
    // UI-thread state. A loader has at most one native fetch in flight.
    private final Map<Object, Request> running = new IdentityHashMap<>();
    private Object visibleFragment;
    private Object failedModel;
    private final Runnable pageProbe = () -> {
        if (visibleFragment != null) request(visibleFragment, false);
    };

    private PlaylistLoadFix(ClassLoader cl) throws ReflectiveOperationException {
        Class<?> fragment = Class.forName(PREFIX + "fragment.PlayListFragment", false, cl);
        Class<?> model = Class.forName(PREFIX + "meta.PlayList", false, cl);
        Class<?> baseHelper = Class.forName(PREFIX + "module.playlist.helper.l", false, cl);
        normalHelper = Class.forName(PREFIX + "module.playlist.helper.q", false, cl);
        Class<?> adapterType = Class.forName(PREFIX + "module.playlist.adapter.d", false, cl);
        Class<?> togetherType = Class.forName(PREFIX + "module.listentogether.b0", false, cl);
        playAll = method(fragment, "t8");
        playlist = method(fragment, "E6");
        helper = method(fragment, "Wb");
        loadAll = method(normalHelper, "p", boolean.class);
        musicCount = method(model, "getMusicCount");
        musicList = method(model, "getMusics");
        videoPlaylist = method(baseHelper, "o", model);
        together = method(togetherType, "m");
        fragmentMusicList = method(fragment, "getMusicList");
        activity = method(fragment, "getActivity");
        view = method(fragment, "getView");
        resumed = method(fragment, "isResumed");
        adapter = method(fragment, "Yb");
        updateAdapter = method(adapterType, "n0", List.class, boolean.class);
        refresh = method(fragment, "U7");
        loadedAll = method(fragment, "gf", boolean.class);
        myPlaylist = method(model, "isMyCreatePl");
        loading = baseHelper.getDeclaredField("a");
        loading.setAccessible(true);
        if (loading.getType() != boolean.class
                || playAll.getReturnType() != void.class
                || !List.class.isAssignableFrom(loadAll.getReturnType())) {
            throw new NoSuchMethodException("Unexpected playlist loader signatures");
        }
    }

    static void install(XposedModule module, ClassLoader cl) throws ReflectiveOperationException {
        PlaylistLoadFix fix = new PlaylistLoadFix(cl);
        Class<?> fragment = fix.playAll.getDeclaringClass();
        module.hook(fix.playAll)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (Looper.myLooper() == Looper.getMainLooper()
                            && fix.request(chain.getThisObject(), true)) return null;
                    return chain.proceed();
                });

        // Page lifecycle and native data-ready signals. Optional: Play All
        // still works if any page hook cannot be installed.
        try {
            module.hook(method(fragment, "onResume"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        if (Looper.myLooper() == Looper.getMainLooper()) {
                            fix.visibleFragment = chain.getThisObject();
                            fix.failedModel = null;
                            fix.scheduleProbe();
                        }
                        return result;
                    });
            module.hook(method(fragment, "onPause"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (Looper.myLooper() == Looper.getMainLooper()) {
                            fix.leave(chain.getThisObject());
                        }
                        return chain.proceed();
                    });
            module.hook(method(fragment, "onDestroyView"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (Looper.myLooper() == Looper.getMainLooper()) {
                            fix.leave(chain.getThisObject());
                        }
                        return chain.proceed();
                    });
        } catch (Throwable e) {
            Log.w(TAG, "Playlist page lifecycle hooks incomplete; Play All fallback retained", e);
        }
        try {
            module.hook(method(fragment, "Ne"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        Object page = chain.getThisObject();
                        fix.main.post(() -> {
                            if (fix.visibleFragment == page) fix.scheduleProbe();
                        });
                        return result;
                    });
            module.hook(fix.updateAdapter)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        Object updated = chain.getThisObject();
                        fix.main.post(() -> {
                            try {
                                if (fix.visibleFragment != null
                                        && fix.adapter.invoke(fix.visibleFragment) == updated) {
                                    fix.scheduleProbe();
                                }
                            } catch (Exception e) {
                                Log.w(TAG, "Playlist data-ready check failed", e);
                            }
                        });
                        return result;
                    });
        } catch (Throwable e) {
            Log.w(TAG, "Playlist data-ready hooks incomplete; Play All fallback retained", e);
        }

        // Native playback of another song invalidates any pending Play All
        // intent, but does not abort the underlying page preload.
        for (Method candidate : fragment.getDeclaredMethods()) {
            Class<?>[] args = candidate.getParameterTypes();
            if ("j7".equals(candidate.getName()) && args.length == 5
                    && args[0] == List.class && args[3] == boolean.class
                    && args[4] == boolean.class && candidate.getReturnType() == void.class) {
                module.hook(candidate)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            if (Looper.myLooper() == Looper.getMainLooper()) fix.cancelPlayback();
                            return chain.proceed();
                        });
            }
        }
        Log.i(TAG, "Installed page playlist preload and Play All fallback (8.10.50 only)");
    }

    private void scheduleProbe() {
        main.removeCallbacks(pageProbe);
        // Let the first page render before starting the remaining fetch.
        main.postDelayed(pageProbe, 250);
    }

    private void leave(Object fragment) {
        if (visibleFragment == fragment) {
            visibleFragment = null;
            failedModel = null;
            main.removeCallbacks(pageProbe);
        }
        for (Request request : running.values()) {
            if (request.fragment == fragment) clearPlayback(request);
        }
    }

    private void cancelPlayback() {
        for (Request request : running.values()) clearPlayback(request);
    }

    private void clearPlayback(Request request) {
        request.wantsPlayback = false;
        ProgressDialog dialog = request.dialog;
        request.dialog = null;
        if (dialog != null && dialog.isShowing()) dialog.dismiss();
    }

    private void waitForPlayback(Request request) {
        if (request.wantsPlayback) return;
        cancelPlayback();
        request.wantsPlayback = true;
        try {
            ProgressDialog dialog = new ProgressDialog(request.host);
            dialog.setMessage("正在加载完整歌单…");
            dialog.setIndeterminate(true);
            dialog.setCancelable(true);
            dialog.setCanceledOnTouchOutside(false);
            dialog.setOnCancelListener(d -> {
                if (request.dialog == dialog) {
                    request.wantsPlayback = false;
                    request.dialog = null;
                    Log.i(TAG, "Play All cancelled; playlist preload continues");
                }
            });
            request.dialog = dialog;
            dialog.show();
        } catch (RuntimeException e) {
            request.dialog = null;
            Log.w(TAG, "Unable to show playlist wait dialog", e);
        }
        Log.i(TAG, "Play All waiting for existing playlist preload");
    }

    private boolean request(Object fragment, boolean play) {
        try {
            Activity host = (Activity) activity.invoke(fragment);
            if (host == null || host.isFinishing() || host.isDestroyed()
                    || !Boolean.TRUE.equals(resumed.invoke(fragment))
                    || !"8.10.50".equals(host.getPackageManager()
                            .getPackageInfo(host.getPackageName(), 0).versionName)) return false;
            Object model = playlist.invoke(fragment);
            Object loader = helper.invoke(fragment);
            View currentView = (View) view.invoke(fragment);
            if (model == null || currentView == null || !normalHelper.isInstance(loader)
                    || Boolean.TRUE.equals(videoPlaylist.invoke(null, model))
                    || Boolean.TRUE.equals(together.invoke(null))) return false;

            Request existing = running.get(loader);
            if (existing != null) {
                if (existing.fragment != fragment || existing.model != model
                        || existing.view != currentView) {
                    // Never attach a new page to a stale loader request.
                    return false;
                }
                if (play) waitForPlayback(existing);
                return play;
            }

            int total = (Integer) musicCount.invoke(model);
            List<?> tracks = (List<?>) musicList.invoke(model);
            List<?> displayed = (List<?>) fragmentMusicList.invoke(fragment);
            if (tracks == null || tracks.isEmpty() || displayed == null || displayed.isEmpty()
                    || total <= 1000) return false;
            if (tracks.size() >= total && displayed.size() >= total) return false;
            if (!play && failedModel == model) return false;
            if (play) failedModel = null;

            // The native model may already be full after leaving/re-entering a
            // page. Reuse it without another request if only the adapter is stale.
            if (tracks.size() >= total) {
                applyFullList(fragment, model, new ArrayList<>(tracks), total);
                return false; // Original click proceeds normally.
            }
            Request request = new Request(fragment, model, loader, host, currentView);
            running.put(loader, request);
            if (play) waitForPlayback(request);
            Log.i(TAG, "Playlist preload started: " + tracks.size() + "/" + total
                    + (play ? " (Play All fallback)" : " (page)"));
            try {
                new Thread(() -> preload(request), "NCM-playlist-preload").start();
            } catch (RuntimeException | Error e) {
                running.remove(loader);
                clearPlayback(request);
                throw e;
            }
            return play;
        } catch (Exception e) {
            Log.e(TAG, "Unable to start playlist preload; original playback unchanged", e);
            return false;
        }
    }

    private void preload(Request request) {
        List<?> result = null;
        Throwable failure = null;
        try {
            // The native p(false) method is synchronized and performs its own
            // batched fetch, metadata reconciliation and original ordering.
            synchronized (request.loader) {
                if (loading.getBoolean(request.loader)) {
                    throw new IllegalStateException("Native playlist loader is busy");
                }
                try {
                    List<?> loaded = (List<?>) loadAll.invoke(request.loader, false);
                    if (loaded != null) result = new ArrayList<>(loaded);
                } finally {
                    // Native ShuffleAllMusicTask.onError also clears this flag.
                    if (loading.getBoolean(request.loader)) {
                        loading.setBoolean(request.loader, false);
                    }
                }
            }
        } catch (Exception e) {
            failure = e;
        }
        List<?> completed = result;
        Throwable error = failure;
        main.post(() -> finish(request, completed, error));
    }

    private void finish(Request request, List<?> result, Throwable error) {
        if (running.get(request.loader) != request) return;
        running.remove(request.loader);
        boolean play = request.wantsPlayback;
        clearPlayback(request);
        try {
            if (request.host.isFinishing() || request.host.isDestroyed()
                    || !Boolean.TRUE.equals(resumed.invoke(request.fragment))
                    || activity.invoke(request.fragment) != request.host
                    || view.invoke(request.fragment) != request.view
                    || playlist.invoke(request.fragment) != request.model
                    || helper.invoke(request.fragment) != request.loader) return;
            if (error != null) throw new IllegalStateException("Native load failed", error);
            int total = (Integer) musicCount.invoke(request.model);
            List<?> tracks = (List<?>) musicList.invoke(request.model);
            if (result == null || result.isEmpty() || tracks == null
                    || tracks.size() < total || result.size() < total) {
                throw new IllegalStateException("Incomplete playlist: "
                        + (result == null ? 0 : result.size()) + "/" + total);
            }
            applyFullList(request.fragment, request.model, result, total);
            Log.i(TAG, "Playlist preload complete: " + total + "/" + total
                    + (play ? " (play requested)" : " (silent)"));
            if (play && Boolean.TRUE.equals(resumed.invoke(request.fragment))) {
                playAll.invoke(request.fragment);
            }
        } catch (Exception e) {
            failedModel = request.model;
            Log.e(TAG, "Full playlist preload failed", e);
            if (play && !request.host.isFinishing() && !request.host.isDestroyed()) {
                Toast.makeText(request.host, "完整歌单加载失败，请重试", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void applyFullList(Object fragment, Object model, List<?> result, int total)
            throws ReflectiveOperationException {
        updateAdapter.invoke(adapter.invoke(fragment),
                new ArrayList<>(result), myPlaylist.invoke(model));
        loadedAll.invoke(fragment, true);
        refresh.invoke(fragment);
        List<?> displayed = (List<?>) fragmentMusicList.invoke(fragment);
        if (displayed == null || displayed.size() < total) {
            throw new IllegalStateException("Incomplete playlist adapter");
        }
    }

    private static Method method(Class<?> type, String name, Class<?>... args)
            throws NoSuchMethodException {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(name, args);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                // Continue to the superclass for inherited fragment methods.
            }
        }
        throw new NoSuchMethodException(type.getName() + "." + name);
    }

    private static final class Request {
        final Object fragment, model, loader;
        final Activity host;
        final View view;
        boolean wantsPlayback;
        ProgressDialog dialog;

        Request(Object fragment, Object model, Object loader, Activity host, View view) {
            this.fragment = fragment;
            this.model = model;
            this.loader = loader;
            this.host = host;
            this.view = view;
        }
    }
}
