package dev.chromia;

import android.content.Context;
import android.content.Intent;

/** 把配置广播给 Chrome 进程；设置页和「配置请求」接收器共用。 */
public final class ConfigPusher {

    public static final String ACTION_REQUEST = "dev.chromia.REQUEST";

    /** 读一遍本机配置，整包推给 Chrome。 */
    public static void pushFromStore(Context ctx) {
        if (ctx == null) return;
        push(ctx);
    }

    public static void push(Context ctx) {
        try {
            Intent i = new Intent(Config.ACTION_CONFIG);
            i.setPackage(ModuleMain.PKG);
            i.putExtra("pos", Store.getInt(ctx, Config.K_POS, 0));
            i.putExtra("height", Store.getInt(ctx, Config.K_HEIGHT, 56));
            i.putExtra("color", Config.parseColor(Store.getStr(ctx, Config.K_COLOR, "")));
            i.putExtra("radius", Store.getInt(ctx, Config.K_RADIUS, 0));
            i.putExtra("inset", Store.getInt(ctx, Config.K_INSET, 0));
            i.putExtra("urlsp", Store.getInt(ctx, Config.K_URL_SP, 0));
            i.putExtra("avoid", Store.getBool(ctx, Config.K_AVOID, true));
            i.putExtra("tint", Store.getBool(ctx, Config.K_TINT, true));
            i.putExtra("hide_home", Store.getBool(ctx, Config.K_HIDE_HOME, false));
            i.putExtra("hide_newtab", Store.getBool(ctx, Config.K_HIDE_NEWTAB, false));
            i.putExtra("hide_tabsw", Store.getBool(ctx, Config.K_HIDE_TABSW, false));
            i.putExtra("hide_lock", Store.getBool(ctx, Config.K_HIDE_LOCK, false));
            i.putExtra("hide_hairline", Store.getBool(ctx, Config.K_HIDE_HAIRLINE, true));
            i.putExtra("hide_progress", Store.getBool(ctx, Config.K_HIDE_PROGRESS, false));
            i.putExtra("immersive", Store.getBool(ctx, Config.K_IMMERSIVE, true));
            i.putExtra("status_icons", Store.getInt(ctx, Config.K_STATUS_ICONS, 0));
            i.putExtra("scrim", Store.getInt(ctx, Config.K_SCRIM, 0));
            i.putExtra("scroll_hide", Store.getBool(ctx, Config.K_SCROLL_HIDE, true));
            i.putExtra("homepage", Store.getStr(ctx, Config.K_HOMEPAGE, ""));
            i.putExtra("debug", Store.getBool(ctx, Config.K_DEBUG, false));
            i.putExtra("slim", Store.getBool(ctx, Config.K_SLIM, true));
            i.putExtra("safari", Store.getBool(ctx, Config.K_SAFARI, false));
            ctx.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    /** 备用通道：广播被系统拦时，Chrome 侧自己来 Provider 拉。 */
    public static void requestFromChrome(Context chromeCtx) {
        try {
            Intent i = new Intent(ACTION_REQUEST);
            i.setPackage("dev.chromia");
            chromeCtx.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    private ConfigPusher() {
    }
}