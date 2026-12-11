package dev.chromia;

import java.lang.reflect.Field;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** 自定义主页：拦下「新标签页」的加载请求，换成用户设定的网址。 */
public final class HomepageHook {

    private static String sHome = "";
    private static long sHomeAt = 0L;
    private static ClassLoader sLoader;
    private static boolean sInstalled;

    private static String home() {
        long now = System.currentTimeMillis();
        if (now - sHomeAt > 3000L) {
            sHomeAt = now;
            try {
                sHome = Config.load().homepage;
            } catch (Throwable t) {
                sHome = "";
            }
        }
        return sHome;
    }

    static void install(XC_LoadPackage.LoadPackageParam lp) {
        sLoader = lp.classLoader;
        ensure();
    }

    /** Chrome 的 chrome split 是懒加载的，TabImpl 可能要先等一次 Activity 创建才找得到。 */
    static void ensure() {
        if (sInstalled || sLoader == null) return;
        try {
            Class<?> tabImpl = XposedHelpers.findClassIfExists(
                    "org.chromium.chrome.browser.tab.TabImpl", sLoader);
            if (tabImpl == null) return;
            sInstalled = true;
            XposedBridge.hookAllMethods(tabImpl, "loadUrl", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        rewrite(param.args);
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.log(ModuleMain.TAG + ": 自定义主页 hook 已安装");
        } catch (Throwable t) {
            XposedBridge.log(ModuleMain.TAG + ": 自定义主页 hook 失败 " + t);
        }
    }

    private static void rewrite(Object[] args) {
        if (args == null) return;
        String home = home();
        if (home == null || home.isEmpty()) return;
        for (int i = 0; i < args.length; i++) {
            Object a = args[i];
            if (a instanceof String) {
                if (isNewTab((String) a)) args[i] = home;
            } else if (a != null && a.getClass().getName().endsWith("LoadUrlParams")) {
                for (Field f : a.getClass().getDeclaredFields()) {
                    if (f.getType() != String.class) continue;
                    try {
                        f.setAccessible(true);
                        Object v = f.get(a);
                        if (v instanceof String && isNewTab((String) v)) {
                            f.set(a, home);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private static boolean isNewTab(String u) {
        if (u == null) return false;
        String s = u.trim().toLowerCase();
        return s.equals("chrome-native://newtab")
                || s.equals("chrome://newtab")
                || s.equals("chrome://newtab/")
                || s.equals("about:newtab");
    }
}