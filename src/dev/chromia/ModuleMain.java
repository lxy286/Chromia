package dev.chromia;

import android.app.Activity;

import java.lang.ref.WeakReference;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class ModuleMain implements IXposedHookLoadPackage {

    public static final String TAG = "Chromia";
    public static final String PKG = "com.android.chrome";

    /** 最近一次活跃的 Chrome Activity，设置页改完立刻热应用。 */
    static volatile WeakReference<Activity> sActivity = new WeakReference<>(null);
    private static boolean sReceiverReady;
    private static boolean sConfigRequested;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!PKG.equals(lp.packageName)) return;
        XposedBridge.log(TAG + ": 已注入进程 " + lp.processName);

        HomepageHook.install(lp);
        UiHooks.start(lp.classLoader);
        hookBarBackground();
        UiPatcher.installPainter();
        hookTab(lp.classLoader);

        // 兜底触发：Application 创建完再轮询一次（Chrome 的 Application 在 base.dex 里，必定会跑）
        try {
            Class<?> app = XposedHelpers.findClassIfExists(
                    "org.chromium.chrome.browser.base.SplitChromeApplication", lp.classLoader);
            if (app != null) {
                XposedBridge.hookAllMethods(app, "onCreate", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        UiHooks.start(param.thisObject.getClass().getClassLoader());
                    }
                });
            }
        } catch (Throwable ignored) {
        }
    }

    private static int sBgHookLog;

    /**
     * 抓住当前标签页的 WebContents。
     * Chrome 的刷新 / 后退 / 前进在工具栏上没有按钮，只能走网页导航栈；
     * 而 getActivityTab 这类 Activity 方法名随版本变、反射不可靠，
     * 改成等 Chrome 自己调 Tab.getWebContents() 时把结果留下来。
     */
    private static void hookTab(ClassLoader cl) {
        try {
            Class<?> tab = XposedHelpers.findClassIfExists(
                    "org.chromium.chrome.browser.tab.TabImpl", cl);
            if (tab == null) tab = XposedHelpers.findClassIfExists(
                    "org.chromium.chrome.browser.tab.Tab", cl);
            if (tab == null) {
                XposedBridge.log(TAG + ": 找不到 Tab 类，刷新/前进后退只能走旧路径");
                return;
            }
            XposedBridge.hookAllMethods(tab, "getWebContents", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object wc = p.getResult();
                        if (wc != null) UiPatcher.rememberWebContents(wc);
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook Tab 失败 " + t);
        }
    }

    /**
     * Chrome 每次刷新主题都会重设工具栏底色（setBackground/setBackgroundColor），
     * 只在外面刷一次会被覆盖，这里直接在 View 层拦下来换成我们的颜色。
     */
    private static void hookBarBackground() {
        try {
            XC_MethodHook hook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (!(p.thisObject instanceof android.view.View)) return;
                        android.view.View v = (android.view.View) p.thisObject;
                        // 地址栏胶囊：Chrome 会反复给 location_bar / url_bar 设一层圆角底色，
                        // 在玻璃卡里就是"底栏里还嵌着一条深色条"。悬浮/玻璃下全部按住。
                        if (UiPatcher.isPillLayer(v)) {
                            if (Config.load().isFloating() && p.args != null && p.args.length >= 1) {
                                if (p.args[0] instanceof Integer) p.args[0] = Integer.valueOf(0);
                                else p.args[0] = null;
                            }
                            return;
                        }
                        if (!UiPatcher.isBarLayer(v)) return;
                        Config c = Config.load();
                        int fill = UiPatcher.barFill(c);
                        if (sBgHookLog < 6) {
                            sBgHookLog++;
                            XposedBridge.log(TAG + ": 底色被重设 id=" + v.getId()
                                    + " color=" + Integer.toHexString(Config.load().color)
                                    + " pos=" + Config.load().pos);
                        }
                        // 一律改成透明，底色由 UiPatcher.installPainter() 在 draw 时铺
                        if (p.args != null && p.args.length >= 1) {
                            if (p.args[0] instanceof Integer) {
                                p.args[0] = Integer.valueOf(0);
                            } else {
                                p.args[0] = UiPatcher.TRANSPARENT;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            };
            XposedBridge.hookAllMethods(android.view.View.class, "setBackgroundColor", hook);
            XposedBridge.hookAllMethods(android.view.View.class, "setBackground", hook);
            // 老 API 这条也要按住：Chrome 有些地方走 setBackgroundDrawable，
            // 漏掉它，地址栏那块深色胶囊就会一直待在玻璃卡中间。
            XposedBridge.hookAllMethods(android.view.View.class, "setBackgroundDrawable", hook);
            // 玻璃卡压在地址栏文字上，字会被压暗、也常常和卡底色撞在一起。
            // 卡是深色就按纯白，卡是浅色就按近黑，两种都不靠卡片自己的配色。
            XposedBridge.hookAllMethods(android.widget.TextView.class, "setTextColor", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (!(p.thisObject instanceof android.view.View)) return;
                        if (!UiPatcher.isPillLayer((android.view.View) p.thisObject)) return;
                        Config c = Config.load();
                        if (!c.isGlass()) return;
                        if (p.args == null || p.args.length != 1) return;
                        int tc = darkOnGlass(c) ? 0xFF121418 : 0xFFFFFFFF;
                        if (p.args[0] instanceof Integer) p.args[0] = Integer.valueOf(tc);
                        else p.args[0] = android.content.res.ColorStateList.valueOf(tc);
                    } catch (Throwable ignored) {
                    }
                }
            });
            // 图标和文字同理：浅色玻璃上原来那套白色图标会整片消失
            XposedBridge.hookAllMethods(android.widget.ImageView.class, "setImageTintList",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                Config c = Config.load();
                                if (!c.isGlass() || !darkOnGlass(c)) return;
                                if (p.args != null && p.args.length == 1
                                        && p.args[0] instanceof android.content.res.ColorStateList) {
                                    p.args[0] = android.content.res.ColorStateList.valueOf(0xFF121418);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            // 悬浮卡片风格下，加载进度条会横在卡片外面；Chrome 会反复把它设回可见，这里也拦一下
            XposedBridge.hookAllMethods(android.view.View.class, "setVisibility", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (!(p.thisObject instanceof android.view.View)) return;
                        android.view.View v = (android.view.View) p.thisObject;
                        // Chrome 自己的底部图层（标签组条、bottom_container）不能和悬浮卡同时出现
                        if (UiPatcher.isExtraBottomLayer(v)) {
                            if (Config.load().isFloating()) {
                                p.args[0] = Integer.valueOf(android.view.View.GONE);
                            }
                            return;
                        }
                        if (!UiPatcher.isProgressBar(v)) return;
                        Config c = Config.load();
                        if (c.slim && !c.safari && UiPatcher.isPillLayer(v)) {
                            p.args[0] = Integer.valueOf(android.view.View.GONE);
                            return;
                        }
                        if (c.hideProgress || c.isFloating()) {
                            p.args[0] = Integer.valueOf(android.view.View.GONE);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            // Chrome 会拿现有背景去改色（GradientDrawable.setColor），把我们的改回深灰
            XposedBridge.hookAllMethods(android.graphics.drawable.GradientDrawable.class,
                    "setColor", new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            if (UiPatcher.isOurDrawable(p.thisObject)) p.setResult(null);
                        }
                    });
            // 玻璃卡要能看见底下的网页，工具栏就不能是"浮起来的一层"——
// 一旦有 elevation / translationZ，View 会被抬成独立图层，底下画什么都被它自己的
// 背景盖住，45% 的玻璃透过去就是一片黑。这里把这两项按住。
            XC_MethodHook zHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (!(p.thisObject instanceof android.view.View)) return;
                        android.view.View v = (android.view.View) p.thisObject;
                        if (!UiPatcher.isBarLayer(v)) return;
                        if (Config.load().isGlass()) p.args[0] = Float.valueOf(0f);
                    } catch (Throwable ignored) {
                    }
                }
            };
            XposedBridge.hookAllMethods(android.view.View.class, "setElevation", zHook);
            XposedBridge.hookAllMethods(android.view.View.class, "setTranslationZ", zHook);
            XposedBridge.log(TAG + ": 已拦截工具栏底色修改");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook 底色失败 " + t);
        }
    }

    /** 直接读 Android/media 下的配置副本（不依赖 dev.chromia 进程）。 */
    private static boolean readMediaConfig() {
        try {
            java.io.File f = Store.mediaFile();
            if (!f.exists()) return false;
            long len = f.length();
            if (len <= 0 || len > 64 * 1024) return false;
            byte[] buf = new byte[(int) len];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            int n = in.read(buf);
            in.close();
            if (n <= 0) return false;
            boolean ok = Config.fromRaw(new String(buf, 0, n, "UTF-8"));
            if (ok) XposedBridge.log(TAG + ": 从文件读到配置");
            return ok;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": 读配置文件失败 " + t);
            return false;
        }
    }

    /** 玻璃卡是浅色还是深色：浅色卡上的字和图标要反过来用深色。 */
    private static boolean darkOnGlass(Config c) {
        int b = UiPatcher.glassBase(c);
        int lum = (((b >> 16) & 0xFF) * 299 + ((b >> 8) & 0xFF) * 587 + (b & 0xFF) * 114) / 1000;
        return lum > 170;
    }

    /** 接配置：广播（可能被系统拦）+ ContentObserver 监听 Provider 变更（主通道）。 */
    static void ensureReceiver(final android.content.Context ctx) {
        if (sReceiverReady || ctx == null) return;
        sReceiverReady = true;
        try {
            android.content.IntentFilter f = new android.content.IntentFilter(Config.ACTION_CONFIG);
            android.content.BroadcastReceiver r = new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(android.content.Context c, android.content.Intent intent) {
                    Config.fromIntent(intent);
                    Activity a = sActivity.get();
                    if (a != null) UiPatcher.schedule(a);
                }
            };
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(r, f, android.content.Context.RECEIVER_EXPORTED);
            } else {
                ctx.registerReceiver(r, f);
            }
            XposedBridge.log(TAG + ": 配置广播接收器已注册");

            // 设置页改完会写 Settings.Secure，这里跟着刷新（不依赖广播、不依赖对方进程）
            ctx.getContentResolver().registerContentObserver(
                    Config.settingsUri(), false,
                    new android.database.ContentObserver(new android.os.Handler(
                            android.os.Looper.getMainLooper())) {
                        @Override
                        public void onChange(boolean selfChange) {
                            XposedBridge.log(TAG + ": 系统设置里的配置变了，重新读取");
                            pullConfigAsync(ctx);
                        }
                    });
            // 设置页写配置后会 notifyChange，这里跟着重新拉一次（不依赖广播）
            ctx.getContentResolver().registerContentObserver(
                    android.net.Uri.parse(Store.CHANGE_URI), false,
                    new android.database.ContentObserver(new android.os.Handler(
                            android.os.Looper.getMainLooper())) {
                        @Override
                        public void onChange(boolean selfChange) {
                            pullConfigAsync(ctx);
                        }
                    });
            XposedBridge.log(TAG + ": 配置变更监听已注册");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": 注册配置接收失败 " + t);
        }
        pullConfigAsync(ctx);
    }

    /** 跨应用广播会被 ColorOS 拦，用 ContentProvider 拉配置更稳；前几次失败会退避重试。 */
    static void pullConfigAsync(final android.content.Context ctx) {
        pullConfig(ctx, 0);
    }

    private static void pullConfig(final android.content.Context ctx, final int attempt) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                // 1) Settings.Secure：最稳，不依赖 dev.chromia 进程
                try {
                    ok = Config.fromSettings(ctx);
                    if (ok) XposedBridge.log(TAG + ": 从系统设置读到配置");
                } catch (Throwable ignored) {
                }
                // 2) ContentProvider
                if (!ok) {
                    try {
                        android.os.Bundle b = ctx.getContentResolver().call(
                                android.net.Uri.parse("content://" + ConfigProvider.AUTHORITY),
                                ConfigProvider.METHOD_GET, null, null);
                        ok = b != null && Config.fromBundle(b);
                        if (ok) XposedBridge.log(TAG + ": 从 provider 拉到配置");
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + ": provider 拉取失败(" + attempt + ") " + t);
                    }
                }
                // 3) Android/media 下的文件副本
                if (!ok) ok = readMediaConfig();
                if (ok) {
                    Activity a = sActivity.get();
                    if (a != null) UiPatcher.schedule(a);
                }
                if (!ok && attempt < 6) {
                    try {
                        Thread.sleep(700L + attempt * 400L);
                    } catch (InterruptedException ignored) {
                    }
                    pullConfig(ctx, attempt + 1);
                }
            }
        }, "chromia-config-" + attempt).start();
    }
}