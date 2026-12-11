package dev.chromia;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * Chrome 的 UI 类都在「chrome split」里，用自己独立的 ClassLoader 加载，而且懒加载，
 * 所以拿不到 Class 就只能靠反射从 ActivityThread 里捞出正在运行的 Activity，
 * 再用它自己的 ClassLoader 去 hook。
 */
final class UiHooks {

    private static final Set<String> HOOKED = new HashSet<>();
    private static boolean sStarted;
    private static int sPolls;

    static void start(final ClassLoader appLoader) {
        if (sStarted) return;
        sStarted = true;
        Looper main = Looper.getMainLooper();
        if (main == null) return;
        final Handler h = new Handler(main);
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    Activity a = findChromeActivity();
                    if (a != null) {
                        hook(a.getClass());
                        ModuleMain.ensureReceiver(a.getApplicationContext());
                        UiPatcher.schedule(a);
                    } else if (sPolls % 10 == 0) {
                        // 还没有 Activity：顺手用进程自己的 loader 试一次（有时 split 已经合并进来）
                        tryFind(a);
                    }
                } catch (Throwable t) {
                    XposedBridge.log(ModuleMain.TAG + ": 轮询失败 " + t);
                }
                sPolls++;
                if (sPolls < 150) {
                    h.postDelayed(this, 400);
                }
            }

            private void tryFind(Activity unused) {
                for (String n : new String[]{
                        "org.chromium.chrome.browser.ChromeTabbedActivity",
                        "org.chromium.chrome.browser.ChromeTabbedActivity2"}) {
                    try {
                        Class<?> c = Class.forName(n, false, appLoader);
                        hook(c);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, 200);
    }

    private static void hook(Class<?> start) {
        Class<?> c = start;
        while (c != null && c != Activity.class && c != Object.class) {
            String name = c.getName();
            if (!name.startsWith("org.chromium.") && !name.startsWith("com.google.android.apps.chrome")) {
                c = c.getSuperclass();
                continue;
            }
            if (HOOKED.add(name)) {
                for (String m : new String[]{"onCreate", "onStart", "onResume"}) {
                    try {
                        XposedBridge.hookAllMethods(c, m, CALLBACK);
                    } catch (Throwable ignored) {
                    }
                }
                // onCreate 之前才能改窗口表面格式，晚一步就没用了
                XposedBridge.log(ModuleMain.TAG + ": 已挂 " + name);
            }
            c = c.getSuperclass();
        }
    }

    private static final XC_MethodHook CALLBACK = new XC_MethodHook() {
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
            if (!(param.thisObject instanceof Activity)) return;
            Activity a = (Activity) param.thisObject;
            if (!ModuleMain.PKG.equals(a.getPackageName())) return;
            ModuleMain.sActivity = new java.lang.ref.WeakReference<>(a);
            ModuleMain.ensureReceiver(a.getApplicationContext());
            UiPatcher.schedule(a);
        }
    };

    @SuppressWarnings("unchecked")
    static Activity findChromeActivity() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getDeclaredMethod("currentActivityThread").invoke(null);
            if (thread == null) return null;
            Field f = at.getDeclaredField("mActivities");
            f.setAccessible(true);
            Map<Object, Object> records = (Map<Object, Object>) f.get(thread);
            if (records == null) return null;
            Activity fallback = null;
            for (Object rec : records.values()) {
                Field af = rec.getClass().getDeclaredField("activity");
                af.setAccessible(true);
                Object o = af.get(rec);
                if (!(o instanceof Activity)) continue;
                Activity a = (Activity) o;
                if (!ModuleMain.PKG.equals(a.getPackageName())) continue;
                if (fallback == null) fallback = a;
                // Chrome 会同时挂着好几个 Activity（旧的、被盖住的），
                // 谁在前台得看 paused/stopped，不然会抓到一个停在后台的窗口，
                // 于是"怎么改都是原样"。
                boolean paused = bool(rec, "paused");
                boolean stopped = bool(rec, "stopped");
                if (!paused && !stopped) return a;
            }
            return fallback;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean bool(Object rec, String field) {
        try {
            Field f = rec.getClass().getDeclaredField(field);
            f.setAccessible(true);
            Object v = f.get(rec);
            return v instanceof Boolean && (Boolean) v;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private UiHooks() {
    }
}