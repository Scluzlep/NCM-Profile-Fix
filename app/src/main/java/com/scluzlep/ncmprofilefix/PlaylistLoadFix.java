package com.scluzlep.ncmprofilefix;

import android.app.Activity;
import android.app.ProgressDialog;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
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

/** Preload an ordinary music playlist before Play All or a song-row playback. */
final class PlaylistLoadFix {
    private static final String TAG = "NCMProfileFix";
    private static final String PREFIX = "com.netease.cloudmusic.";
    private static final long BUSY_TIMEOUT_MS = 15000;
    private static final long REQUEST_TIMEOUT_MS = 30000;
    private static final long BUSY_POLL_MS = 100;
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
    private boolean replayingSong;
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
        try {
            fix.installSongPlayback(module, cl);
        } catch (Throwable e) {
            Log.w(TAG, "Single-song preload hook unavailable; Play All retained", e);
        }
        Log.i(TAG, "Installed page playlist preload and Play All fallback (8.10.50 only)");
    }

    /**
     * Playlist rows use adapter.e -> DefaultMusicListHostImpl.playOnlineMusicList,
     * not fragment.j7. The native call carries a list, row position, filter
     * music ID and source metadata after the original click checks.
     */
    private void installSongPlayback(XposedModule module, ClassLoader cl)
            throws ReflectiveOperationException {
        Class<?> hostType = Class.forName(PREFIX
                + "ui.component.songitem.DefaultMusicListHostImpl", false, cl);
        Class<?> playlistHost = Class.forName(PREFIX + "module.playlist.adapter.e", false, cl);
        Class<?> infoType = Class.forName(PREFIX + "meta.virtual.PlayExtraInfo", false, cl);
        Class<?> musicType = Class.forName(PREFIX + "meta.MusicInfo", false, cl);
        Method online = method(hostType, "playOnlineMusicList",
                List.class, int.class, long.class, infoType);
        Method getList = method(hostType, "getMusicList");
        Method network = method(hostType, "isNetworkActive");
        Method filterId = method(musicType, "getFilterMusicId");
        Field baseHost = hostType.getDeclaredField("mBaseMusicListHost");
        Field startOffset = hostType.getDeclaredField("mStartPos");
        baseHost.setAccessible(true);
        startOffset.setAccessible(true);
        if (online.getReturnType() != void.class || startOffset.getType() != int.class
                || filterId.getReturnType() != long.class
                || !List.class.isAssignableFrom(getList.getReturnType())) {
            throw new NoSuchMethodException("Unexpected song playback signatures");
        }
        module.hook(online)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (Looper.myLooper() != Looper.getMainLooper() || replayingSong) {
                        return chain.proceed();
                    }
                    Object page = visibleFragment;
                    Object host = chain.getThisObject();
                    boolean deferred = false;
                    try {
                        // Keep other list hosts, search results and offline-only
                        // queues on their native paths. Match the active adapter.
                        if (page != null && playlistHost.isInstance(host)
                                && baseHost.get(host) == adapter.invoke(page)
                                && Boolean.TRUE.equals(network.invoke(host))
                                && chain.getArg(0) instanceof List<?>) {
                            List<?> input = (List<?>) chain.getArg(0);
                            int position = (Integer) chain.getArg(1);
                            long selectedId = (Long) chain.getArg(2);
                            Object extra = chain.getArg(3);
                            int offset = Math.max(0, startOffset.getInt(host));
                            int preferred = Math.max(0, position - offset);
                            // Only a normal full-list click, never a filtered
                            // subset that the native app intentionally built.
                            List<?> current = (List<?>) getList.invoke(host);
                            if (selectedId > 0 && extra != null && !input.isEmpty()
                                    && current != null && input.size() == current.size()
                                    && findSong(input, filterId, selectedId, preferred) >= 0) {
                                Object selectedAdapter = baseHost.get(host);
                                Playback action = () -> {
                                    if (adapter.invoke(page) != selectedAdapter
                                            || baseHost.get(host) != selectedAdapter
                                            || !Boolean.TRUE.equals(network.invoke(host))) {
                                        throw new IllegalStateException("Song playback context changed");
                                    }
                                    List<?> full = (List<?>) getList.invoke(host);
                                    if (full == null || full.isEmpty()) {
                                        throw new IllegalStateException("Full song list unavailable");
                                    }
                                    int total = (Integer) musicCount.invoke(playlist.invoke(page));
                                    if (full.size() < total) {
                                        throw new IllegalStateException("Song list still incomplete");
                                    }
                                    int index = findSong(full, filterId, selectedId, preferred);
                                    if (index < 0) {
                                        throw new IllegalStateException("Selected song no longer in playlist");
                                    }
                                    int nativePosition = index + Math.max(0, startOffset.getInt(host));
                                    Log.i(TAG, "Single-song preload replay: " + full.size()
                                            + " tracks, position=" + index);
                                    replayingSong = true;
                                    try {
                                        online.invoke(host, full, nativePosition, selectedId, extra);
                                    } finally {
                                        replayingSong = false;
                                    }
                                };
                                deferred = request(page, action, true);
                                if (deferred) Log.i(TAG, "Single-song playback waiting for full playlist");
                            }
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "Single-song preload check failed", e);
                    }
                    if (deferred) return null;
                    cancelPlayback();
                    return chain.proceed();
                });
        Log.i(TAG, "Installed single-song playlist preload hook");
    }

    private static int findSong(List<?> tracks, Method filterId, long id, int preferred)
            throws ReflectiveOperationException {
        if (preferred >= 0 && preferred < tracks.size()) {
            Object track = tracks.get(preferred);
            if (track != null && Long.valueOf(id).equals(filterId.invoke(track))) return preferred;
        }
        for (int i = 0; i < tracks.size(); i++) {
            Object track = tracks.get(i);
            if (track != null && Long.valueOf(id).equals(filterId.invoke(track))) return i;
        }
        return -1;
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
        request.playback = null;
        ProgressDialog dialog = request.dialog;
        request.dialog = null;
        if (dialog != null && dialog.isShowing()) dialog.dismiss();
    }

    private void waitForPlayback(Request request, Playback playback) {
        if (request.playback != null) {
            // Most recent click wins; keep the same dialog and native fetch.
            request.playback = playback;
            return;
        }
        cancelPlayback();
        request.playback = playback;
        try {
            ProgressDialog dialog = new ProgressDialog(request.host);
            dialog.setMessage("正在加载完整歌单…");
            dialog.setIndeterminate(true);
            dialog.setCancelable(true);
            dialog.setCanceledOnTouchOutside(false);
            dialog.setOnCancelListener(d -> {
                if (request.dialog == dialog) {
                    request.playback = null;
                    request.dialog = null;
                    Log.i(TAG, "Playback cancelled; playlist preload continues");
                }
            });
            request.dialog = dialog;
            dialog.show();
        } catch (RuntimeException e) {
            request.dialog = null;
            Log.w(TAG, "Unable to show playlist wait dialog", e);
        }
        Log.i(TAG, "Playback waiting for existing playlist preload");
    }

    private boolean request(Object fragment, boolean play) {
        return request(fragment, play ? () -> playAll.invoke(fragment) : null, false);
    }

    private boolean request(Object fragment, Playback playback, boolean song) {
        boolean play = playback != null;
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
                if (play) {
                    if (existing.timedOut) {
                        Toast.makeText(host, "歌单加载仍未结束，请稍后重试", Toast.LENGTH_SHORT).show();
                    } else {
                        waitForPlayback(existing, playback);
                    }
                }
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
                if (song && play) {
                    // The interrupted row call still owns its old list.
                    // Replay with the refreshed adapter, not that old snapshot.
                    try {
                        playback.run();
                    } catch (Exception e) {
                        Log.e(TAG, "Full song playback failed", e);
                        Toast.makeText(host, "完整歌单播放失败，请重试", Toast.LENGTH_SHORT).show();
                    }
                    return true;
                }
                return false; // Original Play All reads the refreshed adapter.
            }
            Request request = new Request(fragment, model, loader, host, currentView);
            running.put(loader, request);
            if (play) waitForPlayback(request, playback);
            Log.i(TAG, "Playlist preload started: " + tracks.size() + "/" + total
                    + (play ? (song ? " (single-song fallback)" : " (Play All fallback)") : " (page)"));
            try {
                new Thread(() -> preload(request), "NCM-playlist-preload").start();
                main.postDelayed(request.watchdog = () -> onTimeout(request), REQUEST_TIMEOUT_MS);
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

    private void onTimeout(Request request) {
        if (running.get(request.loader) != request) return;
        request.timedOut = true;
        boolean play = request.playback != null;
        clearPlayback(request);
        // Keep the in-flight entry until the worker really exits. Never
        // interrupt native code or start a second fetch against a stuck loader.
        Log.w(TAG, "Playlist preload watchdog: " + request.phase + ", elapsed="
                + (SystemClock.elapsedRealtime() - request.startedAt) + "ms");
        if (play && !request.host.isFinishing() && !request.host.isDestroyed()) {
            Toast.makeText(request.host, "歌单加载超时，请稍后重试", Toast.LENGTH_SHORT).show();
        }
    }

    private void preload(Request request) {
        List<?> result = null;
        Throwable failure = null;
        boolean waited = false;
        try {
            for (;;) {
                request.phase = "waiting for loader monitor";
                long waitStart = SystemClock.elapsedRealtime();
                synchronized (request.loader) {
                    long lockedAt = SystemClock.elapsedRealtime();
                    long lockWait = lockedAt - waitStart;
                    if (lockWait >= 100) {
                        Log.i(TAG, "Playlist loader monitor acquired after " + lockWait + "ms");
                    }
                    boolean busy = loading.getBoolean(request.loader);
                    int total = (Integer) musicCount.invoke(request.model);
                    List<?> current = (List<?>) musicList.invoke(request.model);
                    if (!busy && current != null && current.size() >= total && total > 0) {
                        // Native loading may already have finished while we waited.
                        result = new ArrayList<>(current);
                        Log.i(TAG, "Playlist preload reused native result: "
                                + result.size() + "/" + total);
                        break;
                    }
                    if (!busy) {
                        request.phase = "native full load";
                        long fetchStart = SystemClock.elapsedRealtime();
                        Log.i(TAG, "Playlist native load begin: model="
                                + (current == null ? -1 : current.size()) + "/" + total
                                + ", busy=false, waited="
                                + (fetchStart - request.startedAt) + "ms");
                        try {
                            // p(false) takes the same monitor itself and clears
                            // its flag on normal completion. Do not reset it
                            // on success or while a different task owns it.
                            List<?> loaded = (List<?>) loadAll.invoke(request.loader, false);
                            if (loaded != null) result = new ArrayList<>(loaded);
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            // Only this worker entered p() from an idle state,
                            // and still holds its monitor. The app's own
                            // ShuffleAllMusicTask.onError also clears this flag.
                            if (loading.getBoolean(request.loader)) {
                                loading.setBoolean(request.loader, false);
                                Log.w(TAG, "Restored loading flag after own native load exception");
                            }
                            throw e;
                        } finally {
                            Log.i(TAG, "Playlist native load end: returned="
                                    + (result == null ? -1 : result.size())
                                    + ", busy=" + loading.getBoolean(request.loader)
                                    + ", elapsed=" + (SystemClock.elapsedRealtime() - fetchStart)
                                    + "ms");
                        }
                        break;
                    }
                    if (!waited) {
                        waited = true;
                        Log.i(TAG, "Playlist loader busy; waiting for native task: model="
                                + (current == null ? -1 : current.size()) + "/" + total);
                    }
                }
                // Release the monitor before waiting so native completion
                // can acquire it. No sleep or monitor acquisition on UI thread.
                request.phase = "waiting for native loading flag";
                if (SystemClock.elapsedRealtime() - request.startedAt >= BUSY_TIMEOUT_MS) {
                    throw new IllegalStateException("Native playlist loader busy timeout; flag unchanged");
                }
                Thread.sleep(BUSY_POLL_MS);
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            failure = e;
        }
        request.phase = "posting completion";
        List<?> completed = result;
        Throwable error = failure;
        main.post(() -> finish(request, completed, error));
    }

    private void finish(Request request, List<?> result, Throwable error) {
        if (running.get(request.loader) != request) return;
        running.remove(request.loader);
        if (request.watchdog != null) main.removeCallbacks(request.watchdog);
        Log.i(TAG, "Playlist preload worker finished: returned="
                + (result == null ? -1 : result.size()) + ", elapsed="
                + (SystemClock.elapsedRealtime() - request.startedAt)
                + "ms, error=" + (error == null ? "none" : error.getClass().getSimpleName()));
        Playback playback = request.playback;
        boolean play = playback != null;
        clearPlayback(request);
        try {
            if (request.host.isFinishing() || request.host.isDestroyed()
                    || !Boolean.TRUE.equals(resumed.invoke(request.fragment))
                    || activity.invoke(request.fragment) != request.host
                    || view.invoke(request.fragment) != request.view
                    || playlist.invoke(request.fragment) != request.model
                    || helper.invoke(request.fragment) != request.loader) {
                Log.i(TAG, "Playlist preload completion ignored: page changed");
                if (visibleFragment != null) scheduleProbe();
                return;
            }
            if (error != null) throw new IllegalStateException("Native load failed", error);
            int total = (Integer) musicCount.invoke(request.model);
            List<?> tracks = (List<?>) musicList.invoke(request.model);
            List<?> displayed = (List<?>) fragmentMusicList.invoke(request.fragment);
            Log.i(TAG, "Playlist preload counts: expected=" + total
                    + ", returned=" + (result == null ? -1 : result.size())
                    + ", model=" + (tracks == null ? -1 : tracks.size())
                    + ", adapter=" + (displayed == null ? -1 : displayed.size()));
            if (result == null || result.isEmpty() || tracks == null
                    || tracks.size() < total || result.size() < total) {
                throw new IllegalStateException("Incomplete playlist: returned="
                        + (result == null ? -1 : result.size())
                        + ", model=" + (tracks == null ? -1 : tracks.size())
                        + ", expected=" + total);
            }
            // Do not overwrite a newer full native list with a stale snapshot.
            applyFullList(request.fragment, request.model, new ArrayList<>(tracks), total);
            Log.i(TAG, "Playlist preload complete: " + total + "/" + total
                    + (play ? " (play requested)" : " (silent)"));
            if (play && Boolean.TRUE.equals(resumed.invoke(request.fragment))) {
                playback.run();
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
            throw new IllegalStateException("Incomplete playlist adapter: "
                    + (displayed == null ? -1 : displayed.size()) + "/" + total);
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

    @FunctionalInterface
    private interface Playback {
        void run() throws ReflectiveOperationException;
    }

    private static final class Request {
        final Object fragment, model, loader;
        final Activity host;
        final View view;
        Playback playback;
        ProgressDialog dialog;
        final long startedAt = SystemClock.elapsedRealtime();
        volatile String phase = "scheduled";
        boolean timedOut;
        Runnable watchdog;

        Request(Object fragment, Object model, Object loader, Activity host, View view) {
            this.fragment = fragment;
            this.model = model;
            this.loader = loader;
            this.host = host;
            this.view = view;
        }
    }
}
