package dev.chromia;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.HashMap;
import java.util.Map;

/**
 * 配置存储。不用 SharedPreferences：开了 xposedsharedprefs 之后
 * 这个进程里的 SharedPreferences 写入不落地（文件始终是空的），
 * 干脆自己写一个 key=value 文本文件，稳定可预期。
 */
public final class Store {

    private static final String FILE = "chromia.conf";
    private static final Map<String, String> MEM = new HashMap<>();
    private static boolean loaded;

    /** 配置变更通知地址：Chrome 侧注册 ContentObserver 监听它，比广播可靠。 */
    public static final String CHANGE_URI = "content://dev.chromia.cfg/config";

    private static synchronized void ensure(Context ctx) {
        if (loaded) return;
        loaded = true;
        File f = file(ctx);
        if (!f.exists()) {
            // 首次运行：Chrome 侧可能已经在用 Settings.Secure 里的配置，先导进来，两边别打架
            try {
                String raw = android.provider.Settings.Secure.getString(
                        ctx.getContentResolver(), Config.K_SETTINGS);
                if (raw != null && raw.length() > 1) {
                    for (String seg : raw.split("[;\n]")) {
                        int p = seg.indexOf('=');
                        if (p > 0) MEM.put(seg.substring(0, p).trim(), seg.substring(p + 1).trim());
                    }
                }
            } catch (Throwable ignored) {
            }
            return;
        }
        try (FileInputStream in = new FileInputStream(f)) {
            java.io.BufferedReader r = new java.io.BufferedReader(new InputStreamReader(in, "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) {
                int p = line.indexOf('=');
                if (p > 0) MEM.put(line.substring(0, p), line.substring(p + 1));
            }
        } catch (Throwable ignored) {
        }
    }

    private static File file(Context ctx) {
        return new File(ctx.getFilesDir(), FILE);
    }

    public static synchronized void put(Context ctx, String key, String value) {
        ensure(ctx);
        if (value == null) MEM.remove(key);
        else MEM.put(key, value);
        save(ctx);
    }

    /** 设置页和 Chrome 进程共用的配置文件位置：Android/media 下的文件对所有应用可读，
     *  Chrome 不依赖 dev.chromia 进程活着也能读到配置。 */
    public static java.io.File mediaFile() {
        return new java.io.File(android.os.Environment.getExternalStorageDirectory(),
                "Android/media/dev.chromia/chromia.conf");
    }

    private static void save(Context ctx) {
        File f = file(ctx);
        String content = null;
        try {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, String> e : MEM.entrySet()) {
                sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
            }
            content = sb.toString();
            File dir = ctx.getFilesDir();
            if (!dir.exists()) dir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(f)) {
                OutputStreamWriter w = new OutputStreamWriter(out, "UTF-8");
                w.write(content);
                w.flush();
            }
            // 让别的进程也能读（Provider 同进程，这里只是保险）
            f.setReadable(true, false);
            ctx.getFilesDir().setExecutable(true, false);
        } catch (Throwable ignored) {
        }
        // 给 Chrome 进程留一份可读副本
        try {
            if (content != null) {
                File m = mediaFile();
                File md = m.getParentFile();
                if (md != null && !md.exists()) md.mkdirs();
                try (FileOutputStream out = new FileOutputStream(m)) {
                    out.write(content.getBytes("UTF-8"));
                }
                m.setReadable(true, false);
            }
        } catch (Throwable ignored) {
        }
        // 主通道：Settings.Secure（Chrome 读它不需要任何权限，也不依赖本进程存活）
        try {
            if (content != null) {
                android.provider.Settings.Secure.putString(
                        ctx.getContentResolver(), Config.K_SETTINGS, content);
            }
        } catch (Throwable ignored) {
        }
        try {
            ctx.getContentResolver().notifyChange(
                    android.net.Uri.parse(CHANGE_URI), null);
        } catch (Throwable ignored) {
        }
    }

    public static synchronized void clear(Context ctx) {
        ensure(ctx);
        MEM.clear();
        File f = file(ctx);
        if (f.exists()) f.delete();
        save(ctx);
    }

    public static synchronized int getInt(Context ctx, String key, int def) {
        ensure(ctx);
        try {
            String v = MEM.get(key);
            return v == null ? def : Integer.parseInt(v.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    public static synchronized boolean getBool(Context ctx, String key, boolean def) {
        ensure(ctx);
        String v = MEM.get(key);
        return v == null ? def : "1".equals(v.trim()) || "true".equalsIgnoreCase(v.trim());
    }

    public static synchronized String getStr(Context ctx, String key, String def) {
        ensure(ctx);
        String v = MEM.get(key);
        return v == null ? def : v;
    }

    public static synchronized Map<String, String> all(Context ctx) {
        ensure(ctx);
        return new HashMap<>(MEM);
    }

    private Store() {
    }
}