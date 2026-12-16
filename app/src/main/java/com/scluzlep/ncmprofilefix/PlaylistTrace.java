package com.scluzlep.ncmprofilefix;

import android.util.Log;
import android.util.Pair;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/** Read-only playback tracing. Record counts and types, never song or account data. */
final class PlaylistTrace {
    private static final String TAG = "NCMProfileFix";
    private static final String PREFIX = "com.netease.cloudmusic.";

    static void install(XposedModule module, ClassLoader cl) {
        installNamed(module, cl, "fragment.PlayListFragment", "t8", "j7", "yf");
        installNamed(module, cl, "module.playlist.helper.q", "r", "I", "j", "p", "x");
        installNamed(module, cl, "module.playlist.helper.l", "g");
        installNamed(module, cl, "fragment.PlayListFragment$w0", "doInBackground", "onPostExecute");
    }

    private static void installNamed(XposedModule module, ClassLoader cl,
                                     String className, String... names) {
        try {
            Class<?> type = Class.forName(PREFIX + className, false, cl);
            for (String name : names) {
                int matches = 0;
                for (Method method : type.getDeclaredMethods()) {
                    if (!method.getName().equals(name) || Modifier.isAbstract(method.getModifiers())
                            || Modifier.isNative(method.getModifiers())) continue;
                    matches++;
                    try {
                        method.setAccessible(true);
                        observe(module, method);
                        Log.i(TAG, "Trace installed " + signature(method));
                    } catch (Throwable e) {
                        Log.w(TAG, "Trace unavailable " + signature(method), e);
                    }
                }
                if (matches == 0) Log.w(TAG, "Trace method absent " + className + "." + name);
            }
        } catch (Throwable e) {
            Log.w(TAG, "Trace class unavailable " + className, e);
        }
    }

    private static void observe(XposedModule module, Method method) {
        String label = signature(method);
        AtomicInteger calls = new AtomicInteger();
        module.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    int call = calls.incrementAndGet();
                    boolean report = call <= 100;
                    if (report) {
                        try {
                            StringBuilder args = new StringBuilder();
                            for (int i = 0; i < method.getParameterCount(); i++) {
                                if (i > 0) args.append(", ");
                                args.append(describe(chain.getArg(i)));
                            }
                            Log.i(TAG, "Trace > " + label + " #" + call
                                    + " self=" + describe(chain.getThisObject())
                                    + " args=[" + args + "]");
                        } catch (Exception e) {
                            Log.w(TAG, "Trace input unavailable " + label, e);
                        }
                    }
                    Object result = chain.proceed();
                    if (report) {
                        try {
                            Log.i(TAG, "Trace < " + label + " #" + call
                                    + " result=" + describe(result)
                                    + " self=" + describe(chain.getThisObject()));
                        } catch (Exception e) {
                            Log.w(TAG, "Trace output unavailable " + label, e);
                        }
                    }
                    return result;
                });
    }

    private static String signature(Method method) {
        StringBuilder s = new StringBuilder(method.getDeclaringClass().getName()
                .replace(PREFIX, "")).append('.').append(method.getName()).append('(');
        for (Class<?> p : method.getParameterTypes()) {
            if (s.charAt(s.length() - 1) != '(') s.append(',');
            s.append(p.getSimpleName());
        }
        return s.append(')').toString();
    }

    static String describe(Object value) {
        if (value == null) return "null";
        if (value instanceof List<?>) return "List[" + ((List<?>) value).size() + "]";
        if (value instanceof Pair<?, ?>) {
            Pair<?, ?> p = (Pair<?, ?>) value;
            return "Pair(" + describe(p.first) + "," + describe(p.second) + ")";
        }
        if (value instanceof Boolean || value instanceof Integer) return value.getClass().getSimpleName();
        if (value instanceof Object[]) return "Array[" + ((Object[]) value).length + "]";
        String type = value.getClass().getName();
        StringBuilder result = new StringBuilder(type.replace(PREFIX, ""));
        if (type.startsWith(PREFIX + "fragment.PlayListFragment")
                || type.startsWith(PREFIX + "module.playlist.helper.")
                || type.equals(PREFIX + "meta.PlayList")
                || type.startsWith(PREFIX + "module.player.s0.")) {
            appendCount(result, value, "getMusicList");
            appendCount(result, value, "getMusics");
            appendCount(result, value, "getMusicCount");
            appendCount(result, value, "getPlayList");
        }
        return result.toString();
    }

    private static void appendCount(StringBuilder text, Object value, String name) {
        try {
            Method method = value.getClass().getMethod(name);
            if (List.class.isAssignableFrom(method.getReturnType())) {
                Object list = method.invoke(value);
                if (list instanceof List<?>) text.append(' ').append(name)
                        .append('=').append(((List<?>) list).size());
            } else if ("getMusicCount".equals(name) && method.getReturnType() == int.class) {
                text.append(' ').append(name).append('=').append(method.invoke(value));
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // The accessor is not present on every observed type.
        }
    }
}
