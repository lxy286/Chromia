package dev.chromia;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/**
 * 只读配置出口。Chrome 进程启动时通过 ContentResolver.call() 拉一次真实配置，
 * 绕开「跨应用广播被 ColorOS 拦掉」和「XSharedPreferences 读不到文件」两个坑。
 */
public class ConfigProvider extends ContentProvider {

    public static final String AUTHORITY = "dev.chromia.cfg";
    public static final String METHOD_GET = "get";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (!METHOD_GET.equals(method)) return null;
        Context ctx = getContext();
        if (ctx == null) return null;
        Bundle b = new Bundle();
        b.putInt("pos", Store.getInt(ctx, Config.K_POS, 0));
        b.putInt("height", Store.getInt(ctx, Config.K_HEIGHT, 56));
        b.putInt("color", Config.parseColor(Store.getStr(ctx, Config.K_COLOR, "")));
        b.putInt("radius", Store.getInt(ctx, Config.K_RADIUS, 0));
        b.putInt("inset", Store.getInt(ctx, Config.K_INSET, 0));
        b.putInt("urlsp", Store.getInt(ctx, Config.K_URL_SP, 0));
        b.putBoolean("avoid", Store.getBool(ctx, Config.K_AVOID, true));
        b.putBoolean("tint", Store.getBool(ctx, Config.K_TINT, true));
        b.putBoolean("hide_home", Store.getBool(ctx, Config.K_HIDE_HOME, false));
        b.putBoolean("hide_newtab", Store.getBool(ctx, Config.K_HIDE_NEWTAB, false));
        b.putBoolean("hide_tabsw", Store.getBool(ctx, Config.K_HIDE_TABSW, false));
        b.putBoolean("hide_lock", Store.getBool(ctx, Config.K_HIDE_LOCK, false));
        b.putBoolean("hide_hairline", Store.getBool(ctx, Config.K_HIDE_HAIRLINE, true));
        b.putBoolean("hide_progress", Store.getBool(ctx, Config.K_HIDE_PROGRESS, false));
        b.putBoolean("immersive", Store.getBool(ctx, Config.K_IMMERSIVE, true));
        b.putInt("status_icons", Store.getInt(ctx, Config.K_STATUS_ICONS, 0));
        b.putInt("scrim", Store.getInt(ctx, Config.K_SCRIM, 0));
        b.putBoolean("scroll_hide", Store.getBool(ctx, Config.K_SCROLL_HIDE, true));
        b.putString("homepage", Store.getStr(ctx, Config.K_HOMEPAGE, ""));
        b.putBoolean("debug", Store.getBool(ctx, Config.K_DEBUG, false));
        return b;
    }

    // ---------------- 用不到的 CRUD

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}