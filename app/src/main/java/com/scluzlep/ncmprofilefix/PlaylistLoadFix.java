package com.scluzlep.ncmprofilefix;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.widget.Toast;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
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
    // Accessed only on the UI thread.
    private Request pending;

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
        module.hook(fix.playAll)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (Looper.myLooper() == Looper.getMainLooper()
                            && fix.defer(chain.getThisObject())) {
                        return null;
                    }
                    return chain.proceed();
                });
        // Another native playlist playback request supersedes a silent preload.
        // The deferred replay clears pending before it reaches this entry.
        for (Method candidate : fix.playAll.getDeclaringClass().getDeclaredMethods()) {
            Class<?>[] args = candidate.getParameterTypes();
            if ("j7".equals(candidate.getName()) && args.length == 5
                    && args[0] == List.class && args[3] == boolean.class
                    && args[4] == boolean.class && candidate.getReturnType() == void.class) {
                module.hook(candidate)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            if (Looper.myLooper() == Looper.getMainLooper()) fix.pending = null;
                            return chain.proceed();
                        });
            }
        }
        Log.i(TAG, "Installed silent playlist preload hook (8.10.50 only)");
    }

    private boolean defer(Object fragment) {
        try {
            Activity host = (Activity) activity.invoke(fragment);
            if (host == null || host.isFinishing() || host.isDestroyed()
                    || !Boolean.TRUE.equals(resumed.invoke(fragment))
                    || !"8.10.50".equals(host.getPackageManager()
                            .getPackageInfo(host.getPackageName(), 0).versionName)) {
                return false;
            }
            Object model = playlist.invoke(fragment);
            Object loader = helper.invoke(fragment);
            if (pending != null) {
                if (pending.fragment == fragment && pending.model == model
                        && pending.loader == loader) return true;
                // A different Play All request supersedes the previous one.
                pending = null;
            }
            if (model == null || !normalHelper.isInstance(loader)
                    || Boolean.TRUE.equals(videoPlaylist.invoke(null, model))
                    || Boolean.TRUE.equals(together.invoke(null))) {
                return false;
            }
            int total = (Integer) musicCount.invoke(model);
            List<?> tracks = (List<?>) musicList.invoke(model);
            if (tracks == null || tracks.isEmpty() || total <= 1000) return false;
            List<?> displayed = (List<?>) fragmentMusicList.invoke(fragment);
            if (tracks.size() >= total && displayed.size() >= total) return false;

            Request request = new Request(fragment, model, loader, host, (View) view.invoke(fragment));
            if (request.view == null) return false;
            pending = request;
            try {
                new Thread(() -> preload(request), "NCM-playlist-preload").start();
            } catch (RuntimeException | Error e) {
                pending = null;
                throw e;
            }
            return true;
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
        if (pending != request) return;
        pending = null;
        try {
            if (request.host.isFinishing() || request.host.isDestroyed()
                    || activity.invoke(request.fragment) != request.host
                    || view.invoke(request.fragment) != request.view
                    || playlist.invoke(request.fragment) != request.model
                    || helper.invoke(request.fragment) != request.loader) {
                return;
            }
            if (error != null) throw new IllegalStateException("Native load failed", error);
            int total = (Integer) musicCount.invoke(request.model);
            List<?> tracks = (List<?>) musicList.invoke(request.model);
            if (result == null || result.isEmpty() || tracks == null
                    || tracks.size() < total || result.size() < total) {
                throw new IllegalStateException("Incomplete playlist: "
                        + (result == null ? 0 : result.size()) + "/" + total);
            }
            // Same UI update used by the application's own full-load task.
            updateAdapter.invoke(adapter.invoke(request.fragment),
                    new ArrayList<>(result), myPlaylist.invoke(request.model));
            loadedAll.invoke(request.fragment, true);
            refresh.invoke(request.fragment);
            List<?> displayed = (List<?>) fragmentMusicList.invoke(request.fragment);
            if (displayed.size() < total) {
                throw new IllegalStateException("Incomplete adapter: " + displayed.size() + "/" + total);
            }
            Log.i(TAG, "Playlist preload complete: " + displayed.size() + "/" + total);
            if (Boolean.TRUE.equals(resumed.invoke(request.fragment))) {
                // Re-enter the original method on the main thread. The loaded
                // count now satisfies the hook and the original method runs.
                playAll.invoke(request.fragment);
            }
        } catch (Exception e) {
            Log.e(TAG, "Full playlist not started", e);
            if (!request.host.isFinishing() && !request.host.isDestroyed()) {
                Toast.makeText(request.host, "完整歌单加载失败，请重试", Toast.LENGTH_SHORT).show();
            }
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

        Request(Object fragment, Object model, Object loader, Activity host, View view) {
            this.fragment = fragment;
            this.model = model;
            this.loader = loader;
            this.host = host;
            this.view = view;
        }
    }
}
