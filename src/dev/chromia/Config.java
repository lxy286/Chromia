package dev.chromia;

import de.robv.android.xposed.XposedBridge;

/** 模块配置：设置页写入，Chrome 进程内通过 XSharedPreferences 读取。 */
public final class Config {

    public static final String PREFS = "chromia_prefs";
    /**
     * 状态栏"整窗上移"开关。开了网页确实能画到 y=0（状态栏真沉浸），
     * 但 Chrome 的网页 Surface 高度是固定的，上移后底部会缺一条黑带，代价更大，
     * 所以默认关闭，只留代码路径。
     */
    public static final boolean STATUS_SHIFT = false;
    public static final String ACTION_CONFIG = "dev.chromia.CONFIG";

    /** Settings.Secure 里的配置键：模块写、Chrome 读。 */
    public static final String K_SETTINGS = "chromia_conf";

    public static final String K_POS = "bar_pos";              // 0 顶部 1 底部 2 底部悬浮
    public static final String K_HEIGHT = "bar_height";        // dp
    public static final String K_COLOR = "bar_color";          // #AARRGGBB / #RRGGBB，空=不改
    public static final String K_RADIUS = "bar_radius";        // dp
    public static final String K_INSET = "bar_inset";          // dp 左右内缩
    public static final String K_URL_SP = "url_text_sp";       // 0=不改
    public static final String K_AVOID = "content_avoid";      // 底栏时内容避让
    public static final String K_TINT = "auto_tint";           // 按背景亮度自动反色
    public static final String K_HIDE_HOME = "hide_home";
    public static final String K_HIDE_NEWTAB = "hide_newtab";
    public static final String K_HIDE_TABSW = "hide_tabswitcher";
    public static final String K_HIDE_LOCK = "hide_lock";
    public static final String K_HIDE_HAIRLINE = "hide_hairline";
    public static final String K_HIDE_PROGRESS = "hide_progress";
    public static final String K_HOMEPAGE = "homepage";
    public static final String K_IMMERSIVE = "immersive";
    public static final String K_STATUS_ICONS = "status_icons"; // 0 自动 1 深色图标 2 浅色图标
    public static final String K_SCRIM = "status_scrim";      // 状态栏压暗百分比 0-100
    public static final String K_SCROLL_HIDE = "scroll_hide"; // 上下滑动时自动收起/展开底栏
    public static final String K_DEBUG = "debug";
    public static final String K_SLIM = "slim";                // 极简：底栏收成右侧一枚小控件
    public static final String K_SAFARI = "safari";            // Safari 式两行：地址在上、按钮行在下
    public static final String K_LSP = "lsp";                  // LSPosed 管理器式：整条贴底、直角、不透明表面色

    public int pos = 0;
    public int heightDp = 56;
    public int color = 0xF22B2D31;                              // 默认：比 Chrome 主题亮一档的浮起卡片色，0 = 完全跟随主题
    public int radiusDp = 0;
    public int insetDp = 0;
    public int urlSp = 0;
    public boolean avoid = true;
    public boolean autoTint = true;
    public boolean hideHome = false;
    public boolean hideNewTab = false;
    public boolean hideTabSwitcher = false;
    public boolean hideLock = false;
    public boolean hideHairline = false;
    public boolean hideProgress = false;
    public String homepage = "";
    public boolean immersive = true;
    public int statusIcons = 0;
    public int scrim = 0;
    public boolean scrollHide = true;
    public boolean slim = false;
    public boolean safari = false;
    public boolean lsp = false;
    public boolean debug = false;

    public boolean isBottom() {
        return pos != 0;
    }

    public boolean isFloating() {
        return pos == 2 || pos == 3;
    }

    /** 液态玻璃：半透明玻璃卡 + 高光描边 */
    public boolean isGlass() {
        return pos == 3;
    }

    public String key() {
        return pos + "|" + heightDp + "|" + color + "|" + radiusDp + "|" + insetDp + "|" + urlSp + "|"
                + avoid + "|" + autoTint + "|" + hideHome + "|" + hideNewTab + "|" + hideTabSwitcher + "|"
                + hideLock + "|" + hideHairline + "|" + hideProgress + "|" + immersive + "|" + scrollHide
                + "|" + slim + "|" + safari + "|" + lsp;
    }

    private static volatile Config cached;
    private static volatile long cachedAt = 0L;
    private static volatile boolean sFromIntent = false;

    /** 设置页广播过来的配置，进程内直接生效（不依赖 prefs 文件权限）。 */
    public static void fromIntent(android.content.Intent i) {
        if (i == null) return;
        Config c = new Config();
        c.pos = i.getIntExtra("pos", 0);
        c.heightDp = i.getIntExtra("height", 56);
        c.color = i.getIntExtra("color", 0);
        c.radiusDp = i.getIntExtra("radius", 0);
        c.insetDp = i.getIntExtra("inset", 0);
        c.urlSp = i.getIntExtra("urlsp", 0);
        c.avoid = i.getBooleanExtra("avoid", true);
        c.autoTint = i.getBooleanExtra("tint", true);
        c.hideHome = i.getBooleanExtra("hide_home", false);
        c.hideNewTab = i.getBooleanExtra("hide_newtab", false);
        c.hideTabSwitcher = i.getBooleanExtra("hide_tabsw", false);
        c.hideLock = i.getBooleanExtra("hide_lock", false);
        c.hideHairline = i.getBooleanExtra("hide_hairline", true);
        c.hideProgress = i.getBooleanExtra("hide_progress", false);
        c.immersive = i.getBooleanExtra("immersive", true);
        c.statusIcons = i.getIntExtra("status_icons", 0);
        c.scrim = i.getIntExtra("scrim", 0);
        c.scrollHide = i.getBooleanExtra("scroll_hide", true);
        c.slim = i.getBooleanExtra("slim", true);
        c.safari = i.getBooleanExtra("safari", false);
        c.lsp = i.getBooleanExtra("lsp", false);
        c.homepage = i.getStringExtra("homepage");
        if (c.homepage == null) c.homepage = "";
        c.debug = i.getBooleanExtra("debug", false);
        cache(c);
        XposedBridge.log(ModuleMain.TAG + " 收到广播配置: 样式=" + c.pos + " 高=" + c.heightDp
                + " 色=" + Integer.toHexString(c.color) + " 圆角=" + c.radiusDp + " 缩=" + c.insetDp);
    }

    /** 从 ContentProvider 拉到的一包配置。 */
    public static boolean fromBundle(android.os.Bundle b) {
        if (b == null) return false;
        Config c = new Config();
        c.pos = b.getInt("pos", 0);
        c.heightDp = b.getInt("height", 56);
        c.color = b.getInt("color", 0);
        c.radiusDp = b.getInt("radius", 0);
        c.insetDp = b.getInt("inset", 0);
        c.urlSp = b.getInt("urlsp", 0);
        c.avoid = b.getBoolean("avoid", true);
        c.autoTint = b.getBoolean("tint", true);
        c.hideHome = b.getBoolean("hide_home", false);
        c.hideNewTab = b.getBoolean("hide_newtab", false);
        c.hideTabSwitcher = b.getBoolean("hide_tabsw", false);
        c.hideLock = b.getBoolean("hide_lock", false);
        c.hideHairline = b.getBoolean("hide_hairline", true);
        c.hideProgress = b.getBoolean("hide_progress", false);
        c.immersive = b.getBoolean("immersive", true);
        c.statusIcons = b.getInt("status_icons", 0);
        c.scrim = b.getInt("scrim", 0);
        c.scrollHide = b.getBoolean("scroll_hide", true);
        c.slim = b.getBoolean("slim", true);
        c.safari = b.getBoolean("safari", false);
        c.lsp = b.getBoolean("lsp", false);
        String h = b.getString("homepage");
        c.homepage = h == null ? "" : h;
        c.debug = b.getBoolean("debug", false);
        cache(c);
        XposedBridge.log(ModuleMain.TAG + " 从 provider 拉到配置: 样式=" + c.pos + " 高=" + c.heightDp
                + " 色=" + Integer.toHexString(c.color) + " 圆角=" + c.radiusDp + " 缩=" + c.insetDp);
        return true;
    }

    /** 从配置文件原文（key=value 逐行）解析。Chrome 进程用它读 Android/media 下的副本。 */
    public static boolean fromRaw(String raw) {
        if (raw == null || raw.trim().isEmpty()) return false;
        java.util.HashMap<String, String> m = new java.util.HashMap<>();
        for (String line : raw.split("[;\n\r]+")) {
            int p = line.indexOf('=');
            if (p > 0) m.put(line.substring(0, p).trim(), line.substring(p + 1).trim());
        }
        if (m.isEmpty()) return false;
        Config c = new Config();
        String v;
        v = m.get(K_POS);
        if (v != null) c.pos = num(v, 0);
        v = m.get(K_HEIGHT);
        if (v != null) c.heightDp = num(v, 56);
        v = m.get(K_COLOR);
        if (v != null) c.color = parseColor(v);
        v = m.get(K_RADIUS);
        if (v != null) c.radiusDp = num(v, 0);
        v = m.get(K_INSET);
        if (v != null) c.insetDp = num(v, 0);
        v = m.get(K_URL_SP);
        if (v != null) c.urlSp = num(v, 0);
        v = m.get(K_AVOID);
        if (v != null) c.avoid = flag(v);
        v = m.get(K_TINT);
        if (v != null) c.autoTint = flag(v);
        v = m.get(K_HIDE_HOME);
        if (v != null) c.hideHome = flag(v);
        v = m.get(K_HIDE_NEWTAB);
        if (v != null) c.hideNewTab = flag(v);
        v = m.get(K_HIDE_TABSW);
        if (v != null) c.hideTabSwitcher = flag(v);
        v = m.get(K_HIDE_LOCK);
        if (v != null) c.hideLock = flag(v);
        v = m.get(K_HIDE_HAIRLINE);
        if (v != null) c.hideHairline = flag(v);
        v = m.get(K_HIDE_PROGRESS);
        if (v != null) c.hideProgress = flag(v);
        v = m.get(K_HOMEPAGE);
        if (v != null) c.homepage = v;
        v = m.get(K_IMMERSIVE);
        if (v != null) c.immersive = flag(v);
        v = m.get(K_STATUS_ICONS);
        if (v != null) c.statusIcons = num(v, 0);
        v = m.get(K_SCRIM);
        if (v != null) c.scrim = num(v, 0);
        v = m.get(K_SCROLL_HIDE);
        if (v != null) c.scrollHide = flag(v);
        v = m.get(K_DEBUG);
        if (v != null) c.debug = flag(v);
        v = m.get(K_SLIM);
        if (v != null) c.slim = flag(v);
        v = m.get(K_SAFARI);
        if (v != null) c.safari = flag(v);
        v = m.get(K_LSP);
        if (v != null) c.lsp = flag(v);
        return cache(c);
    }

    /** 从 Settings.Secure 读配置（Chrome 进程读它不需要权限）。 */
    public static boolean fromSettings(android.content.Context ctx) {
        if (ctx == null) return false;
        try {
            String raw = android.provider.Settings.Secure.getString(
                    ctx.getContentResolver(), K_SETTINGS);
            return fromRaw(raw);
        } catch (Throwable t) {
            return false;
        }
    }

    public static android.net.Uri settingsUri() {
        return android.provider.Settings.Secure.getUriFor(K_SETTINGS);
    }

    private static int num(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static boolean flag(String s) {
        String t = s.trim();
        return "1".equals(t) || "true".equalsIgnoreCase(t);
    }

    private static boolean cache(Config c) {
        cached = c;
        cachedAt = System.currentTimeMillis();
        sFromIntent = true;
        return true;
    }

    /** Chrome 进程内的配置只来自 Provider / 配置文件，拿不到就用默认值。 */
    private static boolean sTriedFile;

    public static Config load() {
        Config hit = cached;
        if (hit != null) return hit;
        if (!sTriedFile) {
            sTriedFile = true;
            tryReadFile();
            hit = cached;
            if (hit != null) return hit;
        }
        Config c = new Config();
        cached = c;
        return c;
    }

    private static void tryReadFile() {
        try {
            java.io.File f = new java.io.File(android.os.Environment.getExternalStorageDirectory(),
                    "Android/media/dev.chromia/chromia.conf");
            if (!f.exists()) return;
            long len = f.length();
            if (len <= 0 || len > 64 * 1024) return;
            byte[] buf = new byte[(int) len];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            int n = in.read(buf);
            in.close();
            if (n > 0) fromRaw(new String(buf, 0, n, "UTF-8"));
        } catch (Throwable ignored) {
        }
    }

    public static int parseColor(String s) {
        if (s == null) return 0;
        s = s.trim();
        if (s.isEmpty()) return 0;
        try {
            if (!s.startsWith("#")) {
                Long v = Long.parseLong(s, 16);
                if (s.length() <= 6) return 0xFF000000 | (int) (long) v;
                return (int) (long) v;
            }
            String h = s.substring(1);
            long v = Long.parseLong(h, 16);
            if (h.length() == 6) return 0xFF000000 | (int) v;
            if (h.length() == 8) return (int) v;
            return 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    public static String toHex(int color) {
        if (color == 0) return "";
        return String.format("#%08X", color);
    }
}


