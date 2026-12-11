package dev.chromia;

import android.app.Activity;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.ImageView;
import android.widget.TextView;
import android.util.TypedValue;

import java.util.WeakHashMap;

import de.robv.android.xposed.XposedBridge;

/**
 * 直接在 Activity 的 View 树上动手脚，不依赖任何会被混淆的类名，
 * 只依赖 Chrome 的资源 id（com.android.chrome:id/xxx）。
 *
 * 注意：Chrome 158 的顶栏由合成器另行绘制一层快照，强行 translationY 移动会留下重影，
 * 所以这里【不再移动工具栏位置】——顶部/底部交给 Chrome 自带设置（设置 → 地址栏 → 位置），
 * 模块只做配色、高度、圆角、内缩、按钮显隐、字号这些真实 View 能改的部分。
 */
public final class UiPatcher {

    private static final WeakHashMap<View, Integer> ORIG_TEXT_SIZE = new WeakHashMap<>();
    private static final WeakHashMap<View, Integer> ORIG_TEXT_COLOR = new WeakHashMap<>();
    private static final WeakHashMap<View, Integer> BASE_PAD_TOP = new WeakHashMap<>();
    private static final WeakHashMap<View, Integer> BASE_H = new WeakHashMap<>();
    private static final WeakHashMap<View, int[]> ORIG_PADDING = new WeakHashMap<>();
    private static final WeakHashMap<View, Integer> WEB_BASE_H = new WeakHashMap<>();
    private static final WeakHashMap<View, android.graphics.drawable.Drawable.ConstantState> ORIG_BG =
            new WeakHashMap<>();

    private static boolean sDumped = false;
    private static String sLastKey = "";
    private static boolean sMarginWarned = false;

    /** Safari 式第二行；为空表示当前不是 Safari 样式 */
    private static SafariRow sSafariRow;
    private static android.widget.TextView sUrlText;
    /** 当前这一帧要不要由我们画底栏（新标签页那种顶部工具栏场景下关掉）。 */
    static volatile boolean sBarActive = true;

    /** 单行 Safari 卡上的域名文字：读 Chrome 自己 url_bar 的文本，自己画在玻璃上。 */
    private static void installUrlText(View ctrl, Config c, int hPx, int rowW) {
        try {
            if (!(ctrl instanceof ViewGroup)) return;
            ViewGroup g = (ViewGroup) ctrl;
            if (sUrlText == null || sUrlText.getParent() != g) {
                sUrlText = new android.widget.TextView(g.getContext());
                sUrlText.setSingleLine(true);
                sUrlText.setEllipsize(android.text.TextUtils.TruncateAt.END);
                sUrlText.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f);
                sUrlText.setGravity(android.view.Gravity.CENTER_VERTICAL);
                sUrlText.setBackground(null);
                sUrlText.setPadding(dp(ctrl, 2), 0, dp(ctrl, 2), 0);
                sUrlText.setClickable(true);
                sUrlText.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        tapChrome(6);
                    }
                });
                android.view.ViewGroup.LayoutParams lp;
                if (g instanceof android.widget.FrameLayout) {
                    android.widget.FrameLayout.LayoutParams flp =
                            new android.widget.FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, hPx,
                                    android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL);
                    flp.leftMargin = dp(ctrl, 20);
                    flp.rightMargin = rowW + dp(ctrl, 10);
                    lp = flp;
                } else {
                    lp = new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, hPx);
                }
                g.addView(sUrlText, lp);
            }
            boolean pale = luminance(glassBase(c)) > 170;
            sUrlText.setTextColor(pale ? 0xFF16181C : 0xFFFFFFFF);
            // 卡是全透的，底下的正文会顶上来，域名必须自己带一层反色描边才读得清
            sUrlText.setShadowLayer(dp(ctrl, 3), 0f, 0f, pale ? 0x80FFFFFF : 0x80000000);
            if (sRoot != null && sRes != null) {
                View ub = find(sRoot, sRes, "url_bar");
                if (ub instanceof android.widget.TextView) {
                    CharSequence t = ((android.widget.TextView) ub).getText();
                    if (t != null && t.length() > 0 && !t.equals(sUrlText.getText())) {
                        sUrlText.setText(t);
                    }
                }
            }
            sUrlText.bringToFront();
        } catch (Throwable t) {
            XposedBridge.log(ModuleMain.TAG + " 地址文字失败 " + t);
        }
    }
    /** 最近一次 apply 的窗口根视图与资源，给 SafariRow 转发点击用 */
    static View sRoot;
    static Resources sRes;

    public static void schedule(final Activity a) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            applySafely(a);
            return;
        }
        View decor = a.getWindow() != null ? a.getWindow().getDecorView() : null;
        if (decor == null) return;
        decor.post(new Runnable() {
            @Override
            public void run() {
                applySafely(a);
            }
        });
    }

    private static void applySafely(final Activity a) {
        try {
            apply(a);
        } catch (Throwable t) {
            XposedBridge.log(ModuleMain.TAG + ": 应用界面修改失败: " + t);
        }
        // Chrome 常常在我们之后才完成底部布局，补一次
        View decor = a.getWindow() != null ? a.getWindow().getDecorView() : null;
        if (decor != null) {
            decor.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        apply(a);
                    } catch (Throwable ignored) {
                    }
                }
            }, 350);
        }
    }

    public static void apply(Activity a) {
        Config c = Config.load();
        Resources res = a.getResources();
        View root = a.getWindow().getDecorView();
        sRoot = root;
        sRes = res;

        // LSPosed 管理器式底栏：一整条贴底、直角、不透明表面色，图标下面带小字。
        // 它沿用玻璃那条管线（容器 alpha 归零 + 把内容自己重画上去），
        // 只是把"玻璃"换成"实心表面"，所以先把生效值改成底部贴边、零圆角。
        if (c.lsp) {
            c.pos = 3;
            c.radiusDp = 0;
            c.insetDp = 0;
            c.heightDp = 80;
            c.slim = false;
            c.safari = false;
        }

        boolean cfgChanged = false;
        if (!c.key().equals(sLastKey)) {
            sLastKey = c.key();
            cfgChanged = true;
            XposedBridge.log(ModuleMain.TAG + " 配置: 样式=" + c.pos + " 高=" + c.heightDp
                    + " 色=" + Integer.toHexString(c.color) + " 圆角=" + c.radiusDp
                    + " 缩=" + c.insetDp + " 字号=" + c.urlSp + " 沉浸=" + c.immersive
                    + " 压暗=" + c.scrim + " 主页=" + c.homepage);
        }

        // 0. 沉浸：状态栏透明 + 内容延伸到状态栏下面
        immersive(a, root, res, c);
        if (c.immersive || c.safari) killStatusInset(root);

        // 0.05 状态栏真沉浸：整窗上移会把网页顶到 y=0，但 Chrome 的网页 Surface
        //      尺寸是固定的，上移之后底部必然缺一条（黑带），代价比收益大。
        //      这里只保留开关位，默认关闭。
        if (c.immersive && Config.STATUS_SHIFT) {
            int sbW = statusBarInset(root);
            if (sbW > 0) {
                ensureWindowShift(root, sbW);
                sWindowShifted = true;
            }
        } else {
            sWindowShifted = false;
        }

        // 0.1 当前不是"浏览网页"的场景（设置页 / 标签切换器 / 键盘弹出 / 全屏视频）：
        //     这条悬浮底栏本来就不该出现。键盘这类场景会反复触发 apply，
        //     所以这道闸门必须放在 apply 里，不然刚收起来又被重新画出来。
        if (c.slim && c.safari) {
            int mode = sceneHideMode(a, root, find(root, res, "control_container"));
            if (mode != 0) {
                if (sDbgLog && sSceneLog++ < 20) {
                    XposedBridge.log(ModuleMain.TAG + " 场景跳过 mode=" + mode + " 因 " + sSceneWhy
                            + " act=" + a.getClass().getSimpleName());
                }
                sBarActive = false;
                sSceneHidden = true;
                if (mode == 1) {
                    // 这类场景（编辑地址栏、标签切换器、Chrome 自己的页面）得让用户能点，
                    // 只能把 Chrome 原生的那条完整还回去，并且所有实例都还原，别留透明的残渣。
                    java.util.ArrayList<View> all = new java.util.ArrayList<>();
                    collectCtrls(root, all, 0);
                    for (int i = 0; i < all.size(); i++) {
                        View v = all.get(i);
                        Integer bh0 = BASE_H.get(v);
                        restoreNativeBar(v, find(root, res, "toolbar_container"),
                                find(root, res, "toolbar"), bh0 == null ? 0 : bh0);
                    }
                    sActiveCtrl = null;
                } else {
                    View cc0 = pickBarCtrl(res, root);
                    if (cc0 != null && !sBarHidden) hideBar(cc0);
                }
                return;
            }
        }

        View ctrl = pickBarCtrl(res, root);
        if (ctrl == null) {
            XposedBridge.log(ModuleMain.TAG + ": 视图树里没有 control_container");
            return;
        }
        sActiveCtrl = ctrl;

        // 0.1 玻璃模式下去掉窗口底色，少一层遮挡总是好的
        if (c.isGlass()) {
            try {
                android.view.Window w = a.getWindow();
                // 状态栏那一条露出来的就是窗口底色。Chrome 的网页画布被锁在状态栏下面，
                // 内容顶不上去，但只要把窗口底色刷成当前网页的主题色，
                // 那条"死黑"就和页面连成一片了——视觉上就是沉浸的。
                int themeColor = chromeThemeColor(a);
                if (themeColor != 0 && (themeColor >>> 24) != 0) {
                    w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                            themeColor | 0xFF000000));
                    if (sDbgLog && (sThemeLog++ % 20) == 0) {
                        XposedBridge.log(ModuleMain.TAG + " 窗口底色→网页主题色 "
                                + Integer.toHexString(themeColor));
                    }
                } else {
                    w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
                }
            } catch (Throwable ignored) {
            }
            // 卡片背后在 View 树里是空的，只能从屏幕上取样
            // 实测：PixelCopy 只能拿到窗口表面，网页在独立的 SurfaceControl 层，截不进来，
            // 取到的永远是窗口底色。这条路关掉，别白耗电。
            if (false) {
                sWeakAct = new java.lang.ref.WeakReference<>(a);
                startBackdropPoll(a, ctrl);
            }
        }

        View toolbarContainer = find(root, res, "toolbar_container");
        View toolbar = find(root, res, "toolbar");

        // 先记下 Chrome 原始的栏高（在任何改动之前），后面算内容避让要用
        Integer baseH = BASE_H.get(ctrl);
        if (baseH == null) {
            int lh = ctrl.getLayoutParams() == null ? 0 : ctrl.getLayoutParams().height;
            baseH = lh > 0 ? lh : ctrl.getHeight();
            BASE_H.put(ctrl, baseH);
        }

        // 0.2 新标签页（大 Google 标志那版）Chrome 会把 control_container 摆到屏幕顶部：
        //     这种页面它用顶部工具栏，位置由 CoordinatorLayout 的 Behavior 每帧算，
        //     margin / gravity 都压不住。此时不做任何接管，保持原生，避免"底栏跑到顶端"。
        if (c.isBottom()) {
            int[] loc = new int[2];
            ctrl.getLocationOnScreen(loc);
            int screenH = res.getDisplayMetrics().heightPixels;
            boolean atTop = loc[1] > 8 && loc[1] < screenH / 3;
            if (atTop) {
                // 首页（大 Google 标志那版）Chrome 用顶部工具栏。Safari 式不接受它跑到顶上：
                // 位置是 Behavior 每帧算的，margin/gravity 压不住，只能整条平移到底部悬浮位。
                if (!(c.slim && c.safari)) {
                    restoreNativeBar(ctrl, toolbarContainer, toolbar, baseH);
                    if (c.debug) XposedBridge.log(ModuleMain.TAG + " 顶部工具栏，放弃接管 y=" + loc[1]);
                    return;
                }
                sForceBottom = true;
            }
        }
        sBarActive = true;
        sDbgLog = c.debug;
        ensureWatch(a, ctrl);

        // 1. 高度
        int hPx = dp(root, c.heightDp);
        // Safari 式：一行地址 + 一行按钮，整块卡高度翻倍
        final boolean safari2 = c.slim && c.safari;
        // Safari 样式压成一行：只有一行高度才整块落在 Chrome 的网页绘制区里，
        // 这样玻璃底才真的能透出网页文字和颜色（两行时上半行背后是窗口底色，透不了）。
        final int fullH = hPx + (c.lsp ? navGestureInset(root) : 0);
        BAR_IDS.add(id(res, "control_container"));
        BAR_IDS.add(id(res, "toolbar_container"));
        BAR_IDS.add(id(res, "toolbar"));
        markBarIds(id(res, "control_container"), id(res, "toolbar_container"), id(res, "toolbar"));
        sIdProgress = id(res, "toolbar_progress_bar_container");
        setHeight(ctrl, fullH);
        // LSPosed 式：上面 56dp 放 Chrome 原生图标，下面 24dp 给小字标签留位
        final int rowH = c.lsp ? dp(root, 56) : hPx;
        setHeight(toolbarContainer, rowH);
        setHeight(toolbar, rowH);
        // 单行了，Chrome 自己的 56dp 工具栏正好铺满，不需要再贴顶。
        // 注意：不要给 toolbar 加 rightMargin 让位——Chrome 的工具栏内部按整宽摆位，
        // 一加 margin 内部 LinearLayout 会被压成负宽，地址栏连同 home 按钮一起不绘制。
        // 单行 Safari 干脆把 Chrome 那套工具栏整体藏掉，地址和按钮全部由我们自己画：
        // 只有这样玻璃才是真的透，而不是被 Chrome 的深色胶囊压在中间。
        if ((safari2 || c.lsp) && toolbarContainer != null && toolbar != null) {
            // 全透 + 原生内容：
            // Chrome 的工具栏底和内容是同一棵 View 里画出来的，开 alpha 底就跟着回来，
            // 玻璃永远被压在下面。所以把整条按到 alpha=0（底消失，玻璃能透出网页），
            // 再由我们把这几个内容子 View 单独 draw 到玻璃之上——
            // 控件本身还在原位，点击还是 Chrome 自己的，位置也不用复刻。
            if (toolbarContainer.getAlpha() != 0f) toolbarContainer.setAlpha(0f);
            if (toolbar.getAlpha() != 0f) toolbar.setAlpha(0f);
            toolbarContainer.setElevation(0f);
            toolbar.setElevation(0f);
            View lb = find(root, res, "location_bar");
            if (lb != null && lb.getAlpha() != 1f) lb.setAlpha(1f);
            View ub2 = find(root, res, "url_bar");
            if (ub2 != null && ub2.getAlpha() != 1f) ub2.setAlpha(1f);
        } else if (toolbarContainer != null && toolbar != null) {
            if (toolbarContainer.getAlpha() != 1f) toolbarContainer.setAlpha(1f);
            if (toolbar.getAlpha() != 1f) toolbar.setAlpha(1f);
        }

        // 2. 左右内缩（用 margin，不动 padding，避免把内容挤变形）
        final int gesture = navGestureInset(root);
        if (c.lsp) sLspGesture = gesture;
        // LSPosed 式底栏是整条贴边的，不留左右缝、不浮起来
        int gap = c.lsp ? 0 : dp(root, c.isFloating() ? Math.max(c.insetDp, 10) : c.insetDp);
        // 玻璃卡离屏幕底留一点距离，浮起来才有卡片的感觉；留太多会露出一条窗口底色。
        int vm = c.lsp ? 0 : (c.isFloating() ? dp(root, c.slim ? 20 : 14) + gesture : 0);
        View pill = ctrl;                     // control_container 的 layoutParams 稳定，Chrome 不会每帧重置

        // 2.1 极简模式：整条横贯的胶囊显得又厚又重，"背后是黑"就特别明显。
        //     把容器收成右侧一小块，视觉上变成一枚悬浮控件，面积一小，底色存在感就没了。
        int slimW = dp(root, (c.slim && !c.safari) ? 152 : 0);
        setMargins(pill, gap, 0, gap, vm);
        // 新标签页那种"大 Google 标志"的界面里，Chrome 会把 control_container 重新按
        // 顶部工具栏摆位，只设 bottomMargin 压不住它。这里显式指定贴底。
        pinToBottom(pill, vm);
        // 整窗为状态栏沉浸上移了 sb，底栏跟着上移，正好用相同位移抵消回原位
        if (sWindowShifted) {
            pill.setTranslationY(sShiftSb);
            sBarBase = sShiftSb;
        }
        if (sForceBottom) {
            pinByTranslation(pill, vm);
            sForceBottom = false;
            if (c.debug) XposedBridge.log(ModuleMain.TAG + " 首页工具栏已平移到悬浮位");
        }
        if (c.debug) {
            try {
                View par = pill.getParent() instanceof View ? (View) pill.getParent() : null;
                int[] loc = new int[2];
                pill.getLocationOnScreen(loc);
                android.view.ViewGroup.LayoutParams raw = pill.getLayoutParams();
                XposedBridge.log(ModuleMain.TAG + " 底栏位置 y=" + loc[1]
                        + " h=" + pill.getHeight()
                        + " 屏高=" + pill.getResources().getDisplayMetrics().heightPixels
                        + " 父=" + (par == null ? "null" : par.getClass().getSimpleName())
                        + " lp=" + (raw == null ? "null" : raw.getClass().getSimpleName()));
                dumpBars(root, res, pill);
            } catch (Throwable ignored) {
            }
        }
        // 收窄必须在 setMargins 之后：margin 里要按收窄后的宽度算左偏移，才能把控件推到右边
        if (slimW > 0) {
            try {
                ViewGroup.LayoutParams raw = pill.getLayoutParams();
                if (raw instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) raw;
                    mlp.width = slimW;
                    mlp.height = hPx;
                    View parent = pill.getParent() instanceof View ? (View) pill.getParent() : null;
                    int pw = parent == null ? 0 : parent.getWidth();
                    if (pw <= slimW) {
                        android.util.DisplayMetrics dm = root.getResources().getDisplayMetrics();
                        pw = dm.widthPixels;
                    }
                    mlp.leftMargin = Math.max(gap, pw - slimW - gap);
                    mlp.rightMargin = gap;
                    pill.setLayoutParams(mlp);
                    if (c.debug) XposedBridge.log(ModuleMain.TAG + " 极简宽 " + slimW + " 左偏 " + mlp.leftMargin);
                }
            } catch (Throwable t) {
                XposedBridge.log(ModuleMain.TAG + " 极简宽失败 " + t);
            }
        }

        // 3. 背景色 / 圆角（悬浮 = iOS 风浮起圆角卡片）
        //    Chrome 的底色不在最外层 control_container 上，只刷一层会被内层不透明背景盖住，
        //    所以这一串容器一起刷，谁在最上面谁的圆角就露出来。
        float radius = dp(root, c.radiusDp);
        if (c.lsp) radius = 0f;
        else if (radius <= 0f && c.isGlass()) radius = dp(root, 30);
        else if (radius <= 0f && c.isFloating()) radius = dp(root, 24);
        int fill = c.color;
        if (c.isGlass()) {
            // 玻璃卡必须让背景透出来，否则底下是 Chrome 的实心底色
            fillBar(ctrl, 0, radius);
            fillBar(toolbarContainer, 0, radius);
            fillBar(toolbar, 0, radius);
            // 注意：这里不能再 autoTint —— 它会拿不透明的玻璃基色把内部 View 刷一遍，
            // 那层不透明色盖在 45% 的玻璃底上，底下的网页就完全透不上来了。
        } else if (fill != 0) {
            fillBar(ctrl, fill, radius);
            fillBar(toolbarContainer, fill, radius);
            fillBar(toolbar, fill, radius);
            if (c.autoTint) autoTint(root, res, fill);
        } else {
            restoreBar(ctrl);
            restoreBar(toolbarContainer);
            restoreBar(toolbar);
        }
        // 3.1 圆角裁剪：Chrome 自己的底色迟早会把我们刷的背景盖掉，
        //     所以直接按圆角形状裁剪整个容器，露出来的就是圆角
        applyRoundClip(ctrl, radius);
        // 玻璃卡要能看见底下的网页：ToolbarPhone 手里还攥着一条不透明的
        // mToolbarBackground，在 onDraw 里画在子 View 底下，玻璃 45% 透过去就是一片深灰。
        // 把这类成员变量清成 null，玻璃才是真的透。
        if (c.isGlass()) {
            killToolbarBackground(ctrl);
            killToolbarBackground(toolbarContainer);
            killToolbarBackground(toolbar);
            // 地址栏那颗胶囊自带不透明底色，压在玻璃上就是一块黑。
            // 清掉它，域名直接浮在玻璃上，才是 iOS 那种样子。
            clearBg(root, res, "location_bar");
            clearBg(root, res, "url_bar");
            clearBg(root, res, "location_bar_container");
            clearBg(root, res, "toolbar_buttons");
        }
        if (c.isFloating()) {
            if (c.isGlass()) {
                // 玻璃卡不再用 elevation：18dp 的投影会在卡片下方垫出一圈暗晕，
                // 看起来像"底栏底下还有一层"。要完全干净就把阴影关掉。
                ctrl.setElevation(0f);
                try {
                    ctrl.setOutlineAmbientShadowColor(0x00000000);
                    ctrl.setOutlineSpotShadowColor(0x00000000);
                } catch (Throwable ignored) {
                }
            } else {
                ctrl.setElevation(dp(root, 6));
                try {
                    ctrl.setOutlineAmbientShadowColor(0x40000000);
                    ctrl.setOutlineSpotShadowColor(0x40000000);
                } catch (Throwable ignored) {
                }
            }
        } else {
            ctrl.setElevation(0f);
        }
        // 加载进度条在悬浮卡片风格下会横在卡片外面，默认收掉
        View progress = find(root, res, "toolbar_progress_bar_container");
        if (progress != null && (c.hideProgress || c.isFloating())) {
            progress.setVisibility(View.GONE);
        }
        // Chrome 会在底栏下面垫一块"下巴"（edge_to_edge_bottom_chin），
        // 悬浮/玻璃卡时它就露成一条黑底，直接不画
        View chin = find(root, res, "edge_to_edge_bottom_chin");
        if (chin != null && c.isFloating()) {
            chin.setVisibility(View.INVISIBLE);
            try {
                if (chin.getBackground() != null) chin.setBackground(null);
            } catch (Throwable ignored) {
            }
        }
        // 卡片四周（左右 10dp、底下 12dp）露出来的那一圈，如果画的是根容器/窗口底色，
        // 看起来就像"底栏底下还垫了一层"。清掉，让它透出后面的网页。
        if (c.isFloating()) {
            try {
                if (root.getBackground() != null) root.setBackground(null);
            } catch (Throwable ignored) {
            }
        }
        // Chrome 底部不止一层：除了承载地址栏的 control_container，
        // 还有 tab_group_ui_container（ScrollingBottomViewResourceFrameLayout，1440x224）
        // 和 bottom_container，它们会在某些页面露出来，和我们的卡片叠成"两个底栏"。
        // 悬浮/玻璃卡是自己画的一层，这两层一律收掉。
        if (c.isFloating()) {
            setGoneIfNotBar(root, res, "tab_group_ui_container");
            setGoneIfNotBar(root, res, "bottom_container");
            setGoneIfNotBar(root, res, "bottombar_stub");
            setGoneIfNotBar(root, res, "bottom_app_bar_container_stub");
            // 这几层哪怕被 Chrome 重新显示，也不带自己的底色，免得在卡片外面垫一层
            for (String n : new String[]{"tab_group_ui_container", "bottom_container"}) {
                View bv = find(root, res, n);
                if (bv != null) {
                    try {
                        if (bv.getBackground() != null) bv.setBackground(null);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        // 3.2 早前靠逐层刷背景兜底，现在底色由 installPainter() 在 dispatchDraw 里直接画，
        //     这里只留一句：不再去动内层 view 的背景，免得把别的东西染成卡片色。
        installPillCover(find(root, res, "location_bar"));
        // 工具栏自己那层不透明底色也停笔，否则玻璃永远压不过它，卡片里看出去是一片黑
        XposedBridge.log(ModuleMain.TAG + " 到达工具栏接管 floating=" + c.isFloating());
        if (c.isFloating()) {
            View[] layers = {ctrl, toolbarContainer, toolbar};
            for (View lv : layers) {
                if (lv == null) continue;
                lv.setWillNotDraw(true);      // 自己不再画那层不透明底
                installDrawSkip(lv);          // 兜底：真画了也拦下来
            }
        }
        // 地址栏胶囊也可能是通过这些 View 的背景画出来的，一并抹掉
        if (c.isFloating()) {
            markPillIds(id(res, "location_bar"), id(res, "url_bar"));
            String[] pillViews = {"location_bar", "url_bar", "location_bar_background_view"};
            for (String n : pillViews) {
                View pv = find(root, res, n);
                if (pv == null) continue;
                if (pv.getBackground() != null) pv.setBackground(null);
            }
            // 胶囊真正的那层：Chrome 的 location_bar_background_view，
            // 它自己不画 background，而是在 onDraw 里描一个 MaterialShapeDrawable，
            // 清背景盖不住，直接把这一层收掉（纯背景层，不含文字）。
            View pillBg = find(root, res, "location_bar_background_view");
            if (pillBg != null && pillBg.getVisibility() != View.GONE) {
                pillBg.setVisibility(View.GONE);
            }
        }

        // 3.5 沉浸式：工具栏顶到状态栏下面时，把工具栏背景铺满状态栏那一条
        if (c.immersive) {
            int sb = statusBarInset(root);
            if (sb > 0) {
                int[] loc = new int[2];
                ctrl.getLocationOnScreen(loc);
                if (loc[1] < sb) {
                    int extra = sb - Math.max(loc[1], 0);
                    setHeight(ctrl, fullH + extra);
                    if (toolbarContainer != null) setHeight(toolbarContainer, hPx + extra);
                    Integer base = BASE_PAD_TOP.get(ctrl);
                    if (base == null) {
                        base = ctrl.getPaddingTop();
                        BASE_PAD_TOP.put(ctrl, base);
                    }
                    if (ctrl.getPaddingTop() != base + extra) {
                        ctrl.setPadding(ctrl.getPaddingLeft(), base + extra,
                                ctrl.getPaddingRight(), ctrl.getPaddingBottom());
                    }
                } else {
                    Integer base = BASE_PAD_TOP.get(ctrl);
                    if (base != null && ctrl.getPaddingTop() != base) {
                        ctrl.setPadding(ctrl.getPaddingLeft(), base,
                                ctrl.getPaddingRight(), ctrl.getPaddingBottom());
                    }
                }
            }
        }

        // 4. 按钮显隐
        setGone(root, res, "home_button", c.hideHome);
        setGone(root, res, "optional_toolbar_button_container", c.hideNewTab);
        setGone(root, res, "tab_switcher_button", c.hideTabSwitcher);
        setGone(root, res, "location_bar_status", c.hideLock);
        setGone(root, res, "toolbar_hairline", c.hideHairline || c.color != 0 || c.isFloating());
        setGone(root, res, "toolbar_progress_bar_container", c.hideProgress);
        // 极简模式：地址栏胶囊被压到只剩几个字母，比没有更难看，整条收掉，
        // 只留主页 / 标签 / 菜单三个圆钮。Safari 单行反过来：地址栏必须在，而且必须是显式的。
        if (c.slim) setGone(root, res, "location_bar", false);
        // Safari 单行：Chrome 自己的工具栏已整条透明，那两个按钮不用再隐藏——
// 藏成 GONE 反而会让"标签切换"的转发失效（不可见控件点不动）。

        // 4.5 全透模式不再自绘按钮：内容全用 Chrome 原生的，位置和点击行为天然一致。
        // 之前那排自绘圆钮还要靠反射转发点击，Chrome 158 的工具栏根本没有
        // back/forward/reload 按钮，转发必然落空，点上去就是"没反应"。
        removeSafariRow();

        // 4.6 Chrome 的工具栏底色不是 View background，而是 ToolbarSceneLayer 画的
        //     （类名混淆，只能按字段类型名找）。它挡在玻璃上面，看起来就"一点都不透"。
        //     把它的底色和 alpha 一起按下去，图标文字在 View 层不受影响。
        try {
            neutralSceneLayer(ctrl);
            neutralSceneLayer(find(root, res, "toolbar"));
            View tb3 = find(root, res, "toolbar");
            if (tb3 != null) {
                int killed = killFillChildren(tb3, tb3.getWidth(), tb3.getHeight());
                if (c.debug && killed > 0 && sFillLog++ < 6) {
                    XposedBridge.log(ModuleMain.TAG + " 按掉工具栏铺底层 " + killed + " 个");
                }
            }
        } catch (Throwable ignored) {
        }

        // 5. 地址栏字号
        applyUrlTextSize(root, res, c);

        // 5.1 玻璃卡上的字和图标跟着卡底色调：浅卡用近黑，深卡用白。
        // Chrome 自己那套 tint 拦不住，只能遍历工具栏子树直接改。
        if (c.isGlass()) {
            recolorBarContent(ctrl);
            clearBarBgRecursive(ctrl, 0);
            // Chrome 在 onResume 之后还会再刷一遍工具栏配色，这里补一次，避免字和图标被改回去
            final View recolorRoot = ctrl;
            ctrl.postDelayed(new Runnable() {
                @Override
                public void run() {
                    recolorBarContent(recolorRoot);
                    clearBarBgRecursive(recolorRoot, 0);
                }
            }, 400);
        }

        // 6. 内容避让：卡片浮起来、变高之后，网页最后一行会被压在卡片下面
        View content = find(root, res, "compositor_view_holder");
        if (content != null) {
            if (c.debug && sDumpedChain++ < 2) {
                dumpInsetsChain(content);
            }
            // Chrome 的网页视图是全屏铺到工具栏下面的，自己不会给底栏留位置，
            // 只有「贴边栏」需要把内容顶上来；悬浮/玻璃卡是浮在网页上的，留出内边距反而会露出一条底色
            int extra = (c.avoid && c.isBottom() && !c.isFloating()) ? hPx : 0;
            if (extra > 0) setBottomPadding(content, extra);
            else restorePadding(content);
            // 玻璃卡要「透」得出来，前提是卡片背后真的有网页。
            // Chrome 的网页视图在工具栏上方就收住了，工具栏背后只剩窗口底色，
            // 所以透明怎么调都是黑的。这里把网页视图往下放开一截，铺到屏幕最底。
            if (c.isGlass()) extendWebToBottom(content, dp(root, c.heightDp));
            // 光把外层 holder 撑高，Chrome 内部的网页视口并不跟着变，底部还是窗口底色。
            // 真正的网页是 contentview，它才是要放开的那一层。
            if (c.isGlass()) {
                View web = find(root, res, "contentview");
                if (web != null) extendWebToBottom(web, dp(root, c.heightDp));
                // 真正常驻的网页画布是 ContentViewRenderView / RenderWidgetHostView，
                // 它们的高度才是网页视口高度，撑高它，底栏背后才会有网页内容。
                View surf = findWebSurface(content != null ? content : root);
                if (surf != null) {
                    XposedBridge.log(ModuleMain.TAG + " 网页画布 " + surf.getClass().getSimpleName()
                            + " " + surf.getWidth() + "x" + surf.getHeight());
                    extendWebToBottom(surf, dp(root, c.heightDp));
                } else {
                    XposedBridge.log(ModuleMain.TAG + " 没找到网页画布");
                }
                // 实测结构：CompositorViewHolder → CompositorView(底色 #0D0E12)
                //                        → FrameLayout(网页视口，比容器矮一个底栏)
                // 把视口拉满、把画布底色清掉，底栏背后才有真正的网页。
                if (content instanceof ViewGroup) {
                    ViewGroup cg = (ViewGroup) content;
                    if (c.safari) fillToBottom(content);
                    XposedBridge.log(ModuleMain.TAG + " 网页容器高=" + content.getHeight()
                            + " 子数=" + cg.getChildCount());
                    for (int i = 0; i < cg.getChildCount(); i++) {
                        View ch = cg.getChildAt(i);
                        String cl = ch.getClass().getSimpleName();
                        // 网页画布自己有一套"顶上移"逻辑（见 layout hook 里的 sWebSurfaceHost），
                        // 不能再跟着补底，否则两者打架。
                        if (c.safari && !"CompositorView".equals(cl)) fillToBottom(ch);
                        XposedBridge.log(ModuleMain.TAG + "   子[" + i + "] " + cl
                                + " " + ch.getWidth() + "x" + ch.getHeight());
                        if ("CompositorView".equals(cl)) {
                            ch.setBackgroundColor(0);
                            // 这层是网页 Surface 的宿主，高度比屏幕矮一截，
                            // 卡片底边以下就会露出窗口底色（那条"黑边"）。
                            // 直接把它拉到整屏高，巡检里再补一次（Chrome 会重置）。
                            android.view.ViewGroup.LayoutParams clp = ch.getLayoutParams();
                            if (clp != null && clp.height > 0 && clp.height < sWebTargetH) {
                                clp.height = sWebTargetH;
                                ch.setLayoutParams(clp);
                                if (c.debug) XposedBridge.log(ModuleMain.TAG + " 网页画布拉到 " + sWebTargetH);
                            }
                            sWebFillView = ch;
                            sWebSurfaceHost = ch;
                            // 画布顶上移实测会被 Chrome 的 Surface 位置覆盖，还会连累底边，
                            // 这里只留高度补偿，不再挪位置。
                            sSurfaceTopSb = 0;
                            // 光把 background 清掉没用，这层的底色是 onDraw 里自己画上去的，
                            // 得把它的 onDraw 整个按掉，底下 SurfaceView 的网页才露得出来
                            installDrawSkip(ch);
                            if (ch instanceof ViewGroup) {
                                ViewGroup cvg = (ViewGroup) ch;
                                for (int j = 0; j < cvg.getChildCount(); j++) {
                                    View sv = cvg.getChildAt(j);
                                    if (sv instanceof android.view.SurfaceView) {
                                        sv.setBackgroundColor(0);
                                        sWebSurface = (android.view.SurfaceView) sv;
                                        hookSurfaceFix();
                                    }
                                }
                            }
                        } else if (ch instanceof android.widget.FrameLayout
                                && ch.getHeight() > 0 && ch.getHeight() < content.getHeight()) {
                            ch.setBackgroundColor(0);
                            ViewGroup.LayoutParams lp2 = ch.getLayoutParams();
                            if (lp2 != null && lp2.height != content.getHeight()) {
                                lp2.height = content.getHeight();
                                ch.setLayoutParams(lp2);
                                XposedBridge.log(ModuleMain.TAG + " 网页视口拉到 "
                                        + content.getHeight() + "px");
                            }
                        }
                    }
                }
            }
            // 6.1 状态栏沉浸：Chrome 把网页容器的顶边压在状态栏下面，上面那一条只剩
            //     窗口底色（#0D0E12），看起来就是一条黑带。把网页容器上移一个状态栏高度、
            //     同时补同样高度，网页就能画到状态栏下面去。
            if ((c.immersive || c.safari) && c.isBottom()) {
                int sb = statusBarInset(root);
                if (c.debug) {
                    int[] wl = new int[2];
                    content.getLocationOnScreen(wl);
                    XposedBridge.log(ModuleMain.TAG + " 沉浸网页 sb=" + sb
                            + " y=" + wl[1] + " h=" + content.getHeight()
                            + " ty=" + (int) content.getTranslationY());
                }
                if (sb > 0) {
                    applyWebTop(content, sb);
                }
            }
            startScrollPoll(content);
        }

        // 7. 上下滑动收起/展开底栏（和相册里那个录屏一个逻辑：往下翻就走开，往回看就回来）
        if (cfgChanged && sBarHidden) showBar(ctrl);
        bindScrollHide(root, ctrl, c);

        if (c.debug && !sDumped) {
            sDumped = true;
            final View fc = ctrl, ftc = toolbarContainer, ftb = toolbar, fcontent = content;
            final int fg = gesture, fh = hPx;
            final float fr = radius;
            root.postDelayed(new Runnable() {
                @Override
                public void run() {
                    diag(fc, "control_container");
                    dumpBgViews(fc, 0, 0);
                    if (ftb != null) {
                        XposedBridge.log(ModuleMain.TAG + "  --- toolbar 子视图 ---");
                        dumpBgViews(ftb, 0, 0);
                    }
                    diag(ftc, "toolbar_container");
                    diag(ftb, "toolbar");
                    diag(fcontent, "compositor_view_holder");
                    if (fcontent != null) {
                        XposedBridge.log(ModuleMain.TAG + "  --- 网页容器子树 ---");
                        dumpBgViews(fcontent, 0, 0);
                    }
                    XposedBridge.log(ModuleMain.TAG + " 几何: 屏幕高=" + root.getHeight()
                            + " 手势=" + fg + " 状态栏=" + statusBarInset(root)
                            + " 圆角px=" + (int) fr + " 高度px=" + fh);
                    dumpCoord(root);
                }
            }, 1200);
        }
    }

    // ---------------------------------------------------------------- 沉浸

    /** 把 coordinator 的每一层子视图摊开：谁在底部、谁可见、占多高。 */
    private static void dumpCoord(View root) {
        View coord = find(root, root.getResources(), "coordinator");
        if (coord == null) coord = root;
        if (!(coord instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) coord;
        XposedBridge.log(ModuleMain.TAG + "  --- coordinator 子视图 " + g.getChildCount() + " 个 ---");
        for (int i = 0; i < g.getChildCount(); i++) {
            View v = g.getChildAt(i);
            String name;
            try {
                name = v.getId() == View.NO_ID ? "无id"
                        : root.getResources().getResourceEntryName(v.getId());
            } catch (Throwable t) {
                name = "?";
            }
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            XposedBridge.log(ModuleMain.TAG + " coord[" + i + "] " + name
                    + " " + v.getClass().getSimpleName()
                    + " vis=" + v.getVisibility()
                    + " y=" + loc[1] + ".." + (loc[1] + v.getHeight())
                    + " x=" + loc[0] + ".." + (loc[0] + v.getWidth())
                    + " ty=" + (int) v.getTranslationY()
                    + " a=" + v.getAlpha());
        }
    }

    // ---------------------------------------------------------------- 滑动收起 / 展开

    /**
     * 参考手机里那段拼多多录屏的手感：
     * 往下翻（手指往上推）底栏整个滑出屏幕，往回翻（手指往下拉）再滑回来，
     * 纯位移、约 100~200ms、不淡出；隐藏期间内容铺满，不留缝。
     *
     * Chrome 的网页滚动发生在合成器里，拿不到 scrollY，只有在触摸事件上判方向。
     */
    private static java.lang.ref.WeakReference<View> sBarRef;
    private static boolean sBarHidden;
    private static long sLastToggle;

    /**
     * 这里只登记底栏实例；真正的方向判断在 startScrollPoll 里（轮询网页滚动位置），
     * 因为 Chrome 158 的网页触摸被原生合成器直接吃掉，View 层只收到 DOWN + CANCEL。
     */
    private static void bindScrollHide(View root, View ctrl, Config c) {
        if (ctrl == null) return;
        sBarRef = new java.lang.ref.WeakReference<>(ctrl);
        // 配置里关掉、或者不是浮起样式，就强制展开，别让人找不到底栏
        if (!c.scrollHide || !c.isFloating()) {
            if (sBarHidden || Math.abs(ctrl.getTranslationY()) > 0.5f) showBar(ctrl);
            stopScrollPoll();
        } else if (sBarHidden) {
            // 换页面/重进前台时先把底栏放回来：上一次页面滚动把它滑出去后，
            // 新页面的滚动位置是 0，轮询永远等不到"往回翻"，底栏就一直不见。
            showBar(ctrl);
            sLastOffset = Integer.MIN_VALUE;
        }
    }
    // ---- 滚动位置轮询：判断用户是在往下翻还是往回翻
    private static android.os.Handler sPoller;
    private static View sPollView;
    private static int sLastOffset = Integer.MIN_VALUE;
    private static boolean sPolling;
    private static int lastLogged = Integer.MIN_VALUE;
    private static int dbgLast = Integer.MIN_VALUE;
    private static int sIdleTicks;
    private static int sUpRun, sDownRun;
    private static int sZeroTicks;
    private static java.lang.ref.WeakReference<View> sOffsetView;
    private static java.lang.reflect.Method sOffsetMethod;

    /**
     * Chrome 的网页触摸被原生合成器直接吃掉（View 层只收到 DOWN + CANCEL，一个 MOVE 都没有），
     * 所以不靠触摸判方向，改成轮询网页滚动位置：位置变大=往下翻，变小=往回翻。
     */
    static void startScrollPoll(final View content) {
        if (content == null) return;
        sPollView = content;
        if (sPolling) return;
        sPolling = true;
        sLastOffset = Integer.MIN_VALUE;
        if (sPoller == null) sPoller = new android.os.Handler(android.os.Looper.getMainLooper());
        sPoller.post(new Runnable() {
            @Override
            public void run() {
                if (!sPolling) return;
                View v = sPollView;
                if (v == null || !v.isAttachedToWindow()) {
                    sPolling = false;
                    return;
                }
                View bar = sBarRef == null ? null : sBarRef.get();
                Config c = Config.load();
                if (bar == null || !c.scrollHide || !c.isFloating()) {
                    sPolling = false;
                    return;
                }
                int off = scrollOffsetOf(v);
                // 采样偶尔会突然读到 0（换了承载滚动的 View 或瞬时读不到），
                // 连续 4 拍仍是 0 才认定页面真的回到顶部，否则跳过，避免假的"往回翻"
                if (off == 0 && sLastOffset > 0) {
                    if (++sZeroTicks < 4) {
                        sPoller.postDelayed(this, 55);
                        return;
                    }
                } else {
                    sZeroTicks = 0;
                }
                if (sLastOffset != Integer.MIN_VALUE && !sSceneHidden) {
                    int d = off - sLastOffset;
                    long now = android.os.SystemClock.uptimeMillis();
                    if (d >= 14) {
                        sUpRun = 0;
                        sDownRun++;
                        // 往下翻：第一拍就收起，露内容更利索
                        if (!sBarHidden && now - sLastToggle > 220) {
                            hideBar(bar);
                            sLastToggle = now;
                        }
                    } else if (d <= -14) {
                        sDownRun = 0;
                        sUpRun++;
                        // 往回翻：连续两拍才算，避免滚到底回弹把底栏弹出来
                        if (sBarHidden && sUpRun >= 2 && now - sLastToggle > 160) {
                            showBar(bar);
                            sLastToggle = now;
                        }
                    } else {
                        sDownRun = 0;
                        sUpRun = 0;
                    }
                    // 页面回到最顶上时底栏一定回来，别让它一直藏着
                    if (off == 0 && sBarHidden && now - sLastToggle > 200) {
                        showBar(bar);
                        sLastToggle = now;
                    }
                }
                sLastOffset = off;
                if (sSceneHidden) {
                    // 场景不适合的时候一律不弹回来，等场景结束由巡检放回
                    sPoller.postDelayed(this, 120);
                    return;
                }
                // 静止 3 秒后降频，页面一动立刻回到 55ms
                int next = 55;
                if (off == lastLogged) {
                    if (++sIdleTicks > 55) next = 220;
                } else {
                    sIdleTicks = 0;
                    lastLogged = off;
                }
                if (c.debug && off != dbgLast) {
                    dbgLast = off;
                    XposedBridge.log(ModuleMain.TAG + " 滚动 " + off + " ty=" + (int) bar.getTranslationY()
                            + " hidden=" + sBarHidden);
                }
                sPoller.postDelayed(this, next);
            }
        });
    }

    static void stopScrollPoll() {
        sPolling = false;
    }

    private static int scrollOffsetOf(View root) {
        // 认定一个承载滚动的 View 就一直用它，读到 0 是页面在顶部，不要随便换人，
        // 换人会读到别的容器（比如 Chrome 自己的底栏容器），数字就乱跳了
        View cached = sOffsetView == null ? null : sOffsetView.get();
        if (cached != null) {
            if (cached.isAttachedToWindow()) return offsetOf(cached);
            sOffsetView = null;
        }
        View found = findOffsetView(root, 0);
        if (found != null) {
            sOffsetView = new java.lang.ref.WeakReference<>(found);
            return offsetOf(found);
        }
        return 0;
    }

    private static int sImmTick;

    /**
     * Chrome 在换页、进出全屏、切标签时会自己重设窗口的系统栏参数，
     * 把状态栏重新刷成不透明的一条。这里隔几拍重申一次，
     * 保证"内容一直在状态栏下面"，不会用着用着又变回一条色带。
     */
    static void ensureImmersive(Activity a) {
        if (a == null || (sImmTick++ % 6) != 0) return;
        try {
            Config c = Config.load();
            if (!c.immersive) return;
            android.view.Window w = a.getWindow();
            if (w == null) return;
            View decor = w.getDecorView();
            if (w.getStatusBarColor() != android.graphics.Color.TRANSPARENT) {
                w.setStatusBarColor(android.graphics.Color.TRANSPARENT);
            }
            int cur = decor.getSystemUiVisibility();
            int want = cur | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (want != cur) decor.setSystemUiVisibility(want);
            if (android.os.Build.VERSION.SDK_INT >= 30) w.setDecorFitsSystemWindows(false);
        } catch (Throwable ignored) {
        }
    }

    /** 全树里挑第一个能给出滚动位置的 View（页面换了才会重新挑）。 */
    private static View findOffsetView(View v, int depth) {
        if (depth > 6 || v == null) return null;
        if (offsetOf(v) != 0) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = findOffsetView(g.getChildAt(i), depth + 1);
                if (f != null) return f;
            }
        }
        return null;
    }

    private static int offsetOf(View v) {
        if (sOffsetMethod == null) {
            try {
                sOffsetMethod = View.class.getDeclaredMethod("computeVerticalScrollOffset");
                sOffsetMethod.setAccessible(true);
            } catch (Throwable t) {
                return 0;
            }
        }
        try {
            return (Integer) sOffsetMethod.invoke(v);
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 整体向下滑出屏幕（含底边距和手势区，保证完全看不见）。 */
    static void hideBar(View bar) {
        if (bar == null) return;
        sBarHidden = true;
        float dist = bar.getHeight() + dp(bar, 10) + navGestureInset(bar.getRootView()) + Math.abs(sBarBase);
        bar.animate().cancel();
        bar.animate()
                .translationY(sBarBase + dist)
                .setDuration(170)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.5f))
                .start();
    }

    static void showBar(View bar) {
        if (bar == null) return;
        sBarHidden = false;
        bar.animate().cancel();
        bar.animate()
                .translationY(sBarBase)
                .setDuration(200)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.8f))
                .start();
    }

    private static void immersive(Activity a, View root, Resources res, Config c) {
        if (!c.immersive) return;
        android.view.Window w = a.getWindow();
        if (w == null) return;
        try {
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
            w.setStatusBarColor(Color.TRANSPARENT);
            w.setNavigationBarColor(Color.TRANSPARENT);
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                // 系统默认会给手势条/导航栏垫一层对比色 scrim，
                // 深色页面下就是一条"底栏底下的黑带"，关掉它才能真正透明。
                w.setNavigationBarContrastEnforced(false);
                w.setStatusBarContrastEnforced(false);
            }
            View decor = w.getDecorView();
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                w.setDecorFitsSystemWindows(false);
                android.view.WindowInsetsController ic = w.getInsetsController();
                // 自动模式下什么都别设：Chrome 自己最清楚当前网页是深色还是浅色，
                // 它会把状态栏图标换成对应的颜色。以前我们按底栏玻璃的亮度去猜，
                // 深色网页上就会出现"黑状态栏 + 黑图标"，看着就是没沉浸。
                if (ic != null && c.statusIcons != 0) {
                    int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    boolean whiteIcons = c.statusIcons == 2;
                    ic.setSystemBarsAppearance(whiteIcons ? 0 : mask, mask);
                }
            }
            applyStatusScrim(a, w, root, c);
        } catch (Throwable t) {
            XposedBridge.log(ModuleMain.TAG + ": 沉浸设置失败 " + t);
        }
    }

    /** 沉浸后状态栏下面是网页内容，压一层黑色渐变遮罩，图标才看得清。 */
    private static void applyStatusScrim(Activity a, android.view.Window w, View root, Config c) {
        View decor = w.getDecorView();
        if (!(decor instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) decor;
        View scrim = g.findViewWithTag("chromia_scrim");
        int sbH = statusBarInset(root);
        if (c.scrim <= 0 || sbH <= 0) {
            if (scrim != null) scrim.setVisibility(View.GONE);
            return;
        }
        int alpha = Math.max(0, Math.min(100, c.scrim));
        int color = (int) (alpha * 2.55f) << 24;
        if (scrim == null) {
            scrim = new View(a);
            scrim.setTag("chromia_scrim");
            scrim.setClickable(false);
            scrim.setFocusable(false);
            scrim.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, sbH);
            lp.gravity = android.view.Gravity.TOP;
            try {
                g.addView(scrim, lp);
            } catch (Throwable t) {
                return;
            }
        } else {
            ViewGroup.LayoutParams lp = scrim.getLayoutParams();
            if (lp != null && lp.height != sbH) {
                lp.height = sbH;
                scrim.setLayoutParams(lp);
            }
            if (scrim.getVisibility() != View.VISIBLE) scrim.setVisibility(View.VISIBLE);
        }
        scrim.setBackgroundColor(color);
    }

    private static int statusBarInset(View root) {
        android.view.WindowInsets insets = root.getRootWindowInsets();
        if (insets != null) {
            int h = insets.getInsets(android.view.WindowInsets.Type.statusBars()).top;
            if (h > 0) return h;
        }
        // decorFitsSystemWindows=false 之后 Chrome 拿到的 statusBars inset 可能被抹成 0，
        // 这时候直接问系统要状态栏高度，不依赖窗口 inset。
        try {
            Resources r = Resources.getSystem();
            int id = r.getIdentifier("status_bar_height", "dimen", "android");
            if (id > 0) {
                int h = r.getDimensionPixelSize(id);
                if (h > 0) return h;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    // ---------------------------------------------------------------- 细节

    /**
     * 把底色刷到真正承载工具栏底色的那几层上。
     * 只认「铺满容器宽度、本身带色块背景」的层，胶囊形地址栏（窄）不会被误伤。
     */
    private static void paintDeep(View v, int color, int depth) {
        if (!(v instanceof ViewGroup) || depth > 3) return;
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) {
            View ch = g.getChildAt(i);
            if (ch.getVisibility() != View.VISIBLE) continue;
            android.graphics.drawable.Drawable bg = ch.getBackground();
            boolean solid = bg instanceof android.graphics.drawable.ColorDrawable
                    || bg instanceof GradientDrawable;
            if (solid && g.getWidth() > 0 && ch.getWidth() >= g.getWidth() * 0.9) {
                if (ORIG_BG.get(ch) == null) ORIG_BG.put(ch, bg.getConstantState());
                GradientDrawable ng = new GradientDrawable();
                ng.setColor(color);
                OUR_DRAWABLES.put(ng, Boolean.TRUE);
                ch.setBackground(ng);
                if (sLastPainted.put(ch, Boolean.TRUE) == null) {
                    String cid = null;
                    try {
                        cid = ch.getResources().getResourceEntryName(ch.getId());
                    } catch (Throwable ignored) {
                    }
                    XposedBridge.log(ModuleMain.TAG + ": 已刷底色 " + ch.getClass().getSimpleName()
                            + " id=" + cid + " 深度=" + depth);
                }
            }
            paintDeep(ch, color, depth + 1);
        }
    }

    private static final java.util.WeakHashMap<View, Boolean> sLastPainted = new java.util.WeakHashMap<>();

    /** 真正承载工具栏底色的那几层（Chrome 会反复重设它们的背景）。 */
    static final java.util.HashSet<Integer> BAR_IDS = new java.util.HashSet<>();

    /** draw 里每帧都要调用，用裸 int 比较避免装箱开销。 */
    private static volatile int sIdCtrl, sIdBarContainer, sIdToolbar, sIdProgress;
    /** 地址栏胶囊（location_bar / url_bar），玻璃卡下要把它们的背景彻底按住。 */
    private static volatile int sIdLocationBar, sIdUrlBar;

    static void markPillIds(int loc, int url) {
        sIdLocationBar = loc;
        sIdUrlBar = url;
    }

    static boolean isPillLayer(View v) {
        if (v == null) return false;
        int id = v.getId();
        return id != 0 && (id == sIdLocationBar || id == sIdUrlBar);
    }

    static void markBarIds(int ctrl, int container, int toolbar) {
        sIdCtrl = ctrl;
        sIdBarContainer = container;
        sIdToolbar = toolbar;
    }

    static boolean isProgressBar(View v) {
        return v != null && sIdProgress != 0 && v.getId() == sIdProgress;
    }

    static boolean isBarLayer(View v) {
        if (v == null) return false;
        int id = v.getId();
        return id != 0 && (id == sIdCtrl || id == sIdBarContainer || id == sIdToolbar);
    }

    static float barRadiusPx(View v, Config c) {
        float d = v.getResources().getDisplayMetrics().density;
        float r = d * c.radiusDp;
        if (r <= 0f) {
            if (c.isGlass()) r = d * 30f;          // 玻璃卡更圆一点
            else if (c.isFloating()) r = d * 24f;
        }
        return r;
    }

    static int barFill(Config c) {
        // 0 = 不改色，跟随 Chrome 主题（这样地址栏胶囊和卡片天然协调）
        return c.color;
    }

    /** 我们自己造出来的背景，Chrome 想改它们的颜色时会被拦下。 */
    static final java.util.WeakHashMap<android.graphics.drawable.Drawable, Boolean> OUR_DRAWABLES =
            new java.util.WeakHashMap<>();

    static boolean isOurDrawable(Object d) {
        return d != null && OUR_DRAWABLES.containsKey(d);
    }

    /** Chrome 改底色时把它换回我们的颜色（否则会被它的主题色覆盖）。 */
    static GradientDrawable barDrawable(View v, int fill) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(barRadiusPx(v, Config.load()));
        OUR_DRAWABLES.put(g, Boolean.TRUE);
        return g;
    }

    private static void applyRoundClip(View v, final float radius) {
        if (v == null) return;
        if (radius <= 0f) {
            if (v.getClipToOutline()) {
                v.setClipToOutline(false);
                v.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
            }
            return;
        }
        if (v.getClipToOutline() && v.getOutlineProvider() instanceof RoundProvider
                && ((RoundProvider) v.getOutlineProvider()).radius == radius) {
            return;
        }
        v.setOutlineProvider(new RoundProvider(radius));
        v.setClipToOutline(true);
    }

    private static final class RoundProvider extends ViewOutlineProvider {
        final float radius;

        RoundProvider(float r) {
            this.radius = r;
        }

        @Override
        public void getOutline(View view, android.graphics.Outline o) {
            o.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
        }
    }

    private static int navGestureInset(View root) {
        android.view.WindowInsets ins = root.getRootWindowInsets();
        if (ins == null) return 0;
        return ins.getInsets(android.view.WindowInsets.Type.systemGestures()).bottom;
    }

    private static void fillBar(View v, int color, float radius) {
        if (v == null) return;
        if (ORIG_BG.get(v) == null && v.getBackground() != null) {
            ORIG_BG.put(v, v.getBackground().getConstantState());
        }
        // 底色不再交给 Drawable：Chrome 会用 tint/主题色把它盖掉。
        // 这里只把背景抹透明，真正上色在 installPainter() 里 draw 时直接画。
        v.setBackgroundColor(0);
    }

    /** 共享的透明背景，避免每次分配。 */
    static final android.graphics.drawable.ColorDrawable TRANSPARENT =
            new android.graphics.drawable.ColorDrawable(0);

    private static final android.graphics.Path sClipPath = new android.graphics.Path();

    // ---- 液态玻璃：画笔与渐变都缓存，避免每帧分配
    private static final android.graphics.Paint sPaint =
            new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
    private static final android.graphics.RectF sRect = new android.graphics.RectF();
    private static android.graphics.LinearGradient sGlossTop, sGlossMid, sGlossBottom;
    private static int sGlossW = -1, sGlossH = -1;
    private static int sGlassLog;
    private static android.graphics.BitmapShader sNoise;

    /** 磨砂颗粒：玻璃质感主要靠它，一次性生成 64x64 平铺。 */
    private static void ensureNoise() {
        if (sNoise != null) return;
        try {
            int n = 64;
            android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                    n, n, android.graphics.Bitmap.Config.ARGB_8888);
            java.util.Random rnd = new java.util.Random(7L);
            int[] px = new int[n * n];
            for (int i = 0; i < px.length; i++) {
                int v = rnd.nextInt(255);
                // 磨砂颗粒要看得出来，太淡就只是一层灰膜；亮度随机、透明度也跟着抖
                int a = 6 + rnd.nextInt(12);
                px[i] = (a << 24) | (v << 16) | (v << 8) | v;
            }
            bmp.setPixels(px, 0, n, 0, 0, n, n);
            sNoise = new android.graphics.BitmapShader(bmp,
                    android.graphics.Shader.TileMode.REPEAT,
                    android.graphics.Shader.TileMode.REPEAT);
        } catch (Throwable ignored) {
        }
    }

    /** 玻璃卡的基色（自定义色去掉透明度；没设色就用深色玻璃）。 */
    static int glassBase(Config c) {
        // 单行 Safari 卡正压在网页上，用浅色玻璃 + 深色字，白底页面上最接近 iOS 的观感
        if (c.slim && c.safari) return 0xFFEDEEF1;
        return c.color == 0 ? 0xFF1C1D21 : (c.color | 0xFF000000);
    }

    // ---- 底栏背景取样：把工具栏正上方那条网页截下来、糊掉，垫到卡片里 ----

    static android.graphics.Bitmap sBarBlur;
    private static boolean sCapBusy;
    private static long sLastCap;
    private static android.view.View sCapTarget;
    private static boolean sPollStarted;

    /** 每 700ms 取一次样，页面不动的时候也懒得重截太多。 */
    private static void startBackdropPoll(final Activity a, final View ctrl) {
        sCapTarget = ctrl;
        if (sPollStarted) return;
        sPollStarted = true;
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        h.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (sCapTarget != null) {
                        View r = sCapTarget.getRootView();
                        if (r != null) {
                            Object tag = r.getTag();
                            // Activity 通过弱引用取，避免长时间持有
                            Activity act = sWeakAct == null ? null : sWeakAct.get();
                            if (act != null) captureBarBackdrop(act, sCapTarget);
                        }
                    }
                } catch (Throwable ignored) {
                }
                h.postDelayed(this, 700);
            }
        });
    }

    private static java.lang.ref.WeakReference<Activity> sWeakAct;

    /**
     * 卡片背后在 View 树里是空的，但屏幕上有东西：工具栏正上方就是网页。
     * 这里直接把这部分像素抓下来模糊，当成卡片的"背景"。位置不完全对齐，
     * 但网页竖向是连续的，色调和纹理基本能接上，看起来就是透了。
     */
    static void captureBarBackdrop(final Activity a, final View ctrl) {
        if (a == null || ctrl == null || sCapBusy) return;
        long now = System.currentTimeMillis();
        if (now - sLastCap < 450) return;
        try {
            android.view.Window w = a.getWindow();
            View decor = w.getDecorView();
            int dw = decor.getWidth(), dh = decor.getHeight();
            int barH = ctrl.getHeight();
            if (dw <= 0 || dh <= 0 || barH <= 0) return;

            int[] loc = new int[2];
            ctrl.getLocationInWindow(loc);
            int bottom = Math.max(0, loc[1] - dpBar(ctrl, 6));
            int top = Math.max(0, bottom - barH);
            if (bottom - top < 12) return;

            int cw = Math.max(2, dw / 7);
            int ch = Math.max(2, (bottom - top) / 7);
            final android.graphics.Bitmap cap =
                    android.graphics.Bitmap.createBitmap(cw, ch,
                            android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Rect src = new android.graphics.Rect(0, top, dw, bottom);

            sCapBusy = true;
            sLastCap = now;
            sCapTarget = ctrl;
            android.view.PixelCopy.request(w, src, cap,
                    new android.view.PixelCopy.OnPixelCopyFinishedListener() {
                        @Override
                        public void onPixelCopyFinished(int result) {
                            sCapBusy = false;
                            if (result == android.view.PixelCopy.SUCCESS) {
                                blurSmall(cap, 3);
                                sBarBlur = cap;
                                if (sCapTarget != null) sCapTarget.invalidate();
                                if (Config.load().debug && (sGlassLog % 30) == 0) {
                                    XposedBridge.log(ModuleMain.TAG + " 取样 "
                                            + cap.getWidth() + "x" + cap.getHeight());
                                }
                            } else if (Config.load().debug) {
                                XposedBridge.log(ModuleMain.TAG + " 取样失败 " + result);
                            }
                        }
                    }, new android.os.Handler(android.os.Looper.getMainLooper()));
        } catch (Throwable t) {
            sCapBusy = false;
        }
    }

    /** 小图上两遍箱式模糊，够快，效果和真高斯几乎看不出差别。 */
    private static void blurSmall(android.graphics.Bitmap bmp, int radius) {
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] px = new int[w * h];
        int[] tmp = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        for (int pass = 0; pass < 2; pass++) {
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    int r = 0, g = 0, b = 0, al = 0, n = 0;
                    for (int k = -radius; k <= radius; k++) {
                        int xx = x + k;
                        if (xx < 0) xx = 0;
                        if (xx >= w) xx = w - 1;
                        int p = px[row + xx];
                        al += (p >>> 24) & 0xFF;
                        r += (p >> 16) & 0xFF;
                        g += (p >> 8) & 0xFF;
                        b += p & 0xFF;
                        n++;
                    }
                    tmp[row + x] = ((al / n) << 24) | ((r / n) << 16) | ((g / n) << 8) | (b / n);
                }
            }
            for (int x = 0; x < w; x++) {
                for (int y = 0; y < h; y++) {
                    int r = 0, g = 0, b = 0, al = 0, n = 0;
                    for (int k = -radius; k <= radius; k++) {
                        int yy = y + k;
                        if (yy < 0) yy = 0;
                        if (yy >= h) yy = h - 1;
                        int p = tmp[yy * w + x];
                        al += (p >>> 24) & 0xFF;
                        r += (p >> 16) & 0xFF;
                        g += (p >> 8) & 0xFF;
                        b += p & 0xFF;
                        n++;
                    }
                    px[y * w + x] = ((al / n) << 24) | ((r / n) << 16) | ((g / n) << 8) | (b / n);
                }
            }
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h);
    }

    private static int dpBar(View v, int val) {
        return Math.round(v.getResources().getDisplayMetrics().density * val);
    }

    /**
     * 把工具栏里的字和图标按卡片亮度重新上色。
     * Chrome 的文字色走 tint / ColorStateList，hook setTextColor 拦不住，
     * 只能遍历到具体控件上直接改：文字改 textColor，图标先清 tint 再上 colorFilter。
     */
    static void recolorBarContent(android.view.View root) {
        if (root == null) return;
        Config c = Config.load();
        int tc = luminance(glassBase(c)) > 170 ? 0xFF121418 : 0xFFFFFFFF;
        sBarTextColor = tc;
        sRecolorHits = 0;
        recolorInto(root, tc, 0);
        if (c.debug) XposedBridge.log(ModuleMain.TAG + " 重上色 tc="
                + Integer.toHexString(tc) + " 命中=" + sRecolorHits);
    }

    static int sRecolorHits = 0;

    /** 玻璃卡上文字/图标的统一前景色，由 recolorBarContent 按卡底色算好。 */
    static volatile int sBarTextColor = 0xFFFFFFFF;

    /** 判断这个 View 是不是在工具栏子树里（沿父链找 control_container）。 */
    static boolean inBarTree(android.view.View v) {
        android.view.View cur = v;
        for (int i = 0; i < 8 && cur != null; i++) {
            if (sIdCtrl != 0 && cur.getId() == sIdCtrl) return true;
            cur = cur.getParent() instanceof android.view.View ? (android.view.View) cur.getParent() : null;
        }
        return false;
    }

    /**
     * 把工具栏子树里所有 View 的背景抹成透明。
     * 玻璃画在 control_container 的 dispatchDraw 之前，只要下层任何一个 View
     * 还带着自己的实心底（地址栏胶囊、toolbar 的 MaterialShape、hairline 之类），
     * 就会整块盖在玻璃上面 —— 看起来就是"一点都不透"。
     * 这里连 drawable 一起处理：有些底是 onDraw 里画的，清 background 不够，
     * 顺手把 drawable 的 alpha 也压到 0。
     */
    static void clearBarBgRecursive(android.view.View v, int depth) {
        if (v == null || depth > 10) return;
        try {
            android.graphics.drawable.Drawable bg = v.getBackground();
            if (bg != null) {
                if (Config.load().debug && sBgKillLog++ < 30) {
                    XposedBridge.log(ModuleMain.TAG + " 抹背景 " + v.getClass().getSimpleName()
                            + " id=" + v.getId() + " bg=" + bg.getClass().getSimpleName());
                }
                try {
                    bg.setAlpha(0);
                } catch (Throwable ignored) {
                }
                v.setBackground(null);
            }
            android.graphics.drawable.Drawable fg = v.getForeground();
            if (fg != null) v.setForeground(null);
            if (v instanceof android.view.ViewGroup) {
                android.view.ViewGroup g = (android.view.ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    clearBarBgRecursive(g.getChildAt(i), depth + 1);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    static int sBgKillLog = 0;

    /**
     * 把 Chrome 工具栏那层 SceneLayer 的底色按掉。
     * 这层的类名是混淆的（ToolbarSceneLayer → 某个短名），但字段类型名里一定带 SceneLayer，
     * 顺着 View 的字段找实例，再调它自己的 setBackgroundColor / setAlpha。
     */
    static void neutralSceneLayer(android.view.View bar) {
        if (bar == null) return;
        try {
            Class<?> k = bar.getClass();
            int guard = 0;
            while (k != null && k != Object.class && guard++ < 14) {
                for (java.lang.reflect.Field f : k.getDeclaredFields()) {
                    if (!f.getType().getName().contains("SceneLayer")) continue;
                    try {
                        f.setAccessible(true);
                        Object sl = f.get(bar);
                        if (sl == null) continue;
                        boolean hit = false;
                        try {
                            sl.getClass().getMethod("setBackgroundColor", int.class).invoke(sl, 0);
                            hit = true;
                        } catch (Throwable ignored) {
                        }
                        try {
                            sl.getClass().getMethod("setAlpha", float.class).invoke(sl, 0f);
                            hit = true;
                        } catch (Throwable ignored) {
                        }
                        if (hit && Config.load().debug && sSceneLog++ < 8) {
                            XposedBridge.log(ModuleMain.TAG + " 按掉 SceneLayer "
                                    + f.getType().getSimpleName() + " @"
                                    + bar.getClass().getSimpleName() + " 字段=" + f.getName());
                        }
                    } catch (Throwable ignored) {
                    }
                }
                k = k.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
    }

    static int sSceneLog = 0;
    static int sFillLog = 0;

    /**
     * 工具栏里有个跟工具栏一样大的"铺底层"（Chrome 的 SceneLayerView）：
     * 它不画图标也不画字，只在 onDraw 里把整条填成 surface 色。
     * 这就是玻璃被压住、怎么调都"不透明"的真凶。
     * 只对"跟工具栏同尺寸的叶子 View"下手，地址栏胶囊和图标按钮都更小，不会被误伤。
     */
    static int killFillChildren(android.view.View bar, int bw, int bh) {
        if (!(bar instanceof android.view.ViewGroup)) return 0;
        android.view.ViewGroup g = (android.view.ViewGroup) bar;
        int n = 0;
        for (int i = 0; i < g.getChildCount(); i++) {
            android.view.View ch = g.getChildAt(i);
            boolean leaf = !(ch instanceof android.view.ViewGroup)
                    || ((android.view.ViewGroup) ch).getChildCount() == 0;
            int cw = ch.getWidth(), chh = ch.getHeight();
            if (leaf && bw > 0 && bh > 0 && cw >= bw - 8 && chh >= bh - 8) {
                if (!ch.willNotDraw()) {
                    ch.setWillNotDraw(true);
                    if (Config.load().debug) {
                        XposedBridge.log(ModuleMain.TAG + " 铺底层 " + ch.getClass().getSimpleName()
                                + " id=" + ch.getId() + " " + cw + "x" + chh);
                    }
                    n++;
                }
                continue;
            }
            n += killFillChildren(ch, bw, bh);
        }
        return n;
    }

    private static void recolorInto(android.view.View v, int tc, int depth) {
        if (v == null || depth > 10) return;
        try {
            if (v instanceof android.widget.TextView) {
                ((android.widget.TextView) v).setTextColor(tc);
                sRecolorHits++;
            } else if (v instanceof android.widget.ImageView) {
                android.widget.ImageView iv = (android.widget.ImageView) v;
                // 清 tint 会让图标回落到 Chrome 自己的灰，跟卡底色一样直接消失；
                // 必须显式设成目标色。
                iv.setImageTintList(android.content.res.ColorStateList.valueOf(tc));
                sRecolorHits++;
            }
            if (v instanceof android.view.ViewGroup) {
                android.view.ViewGroup g = (android.view.ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    recolorInto(g.getChildAt(i), tc, depth + 1);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 液态玻璃：半透明底 + 顶部反光 + 底部内阴影 + 一圈亮边。
     * 圆角裁剪在最后恢复，不会漏到卡片外面。
     */
    private static void drawGlass(android.graphics.Canvas cv, int w, int h, float r, Config c) {
        drawGlassShadow(cv, w, h, r, c);
        drawGlassUnder(cv, w, h, r, c);
        drawGlassOver(cv, w, h, r, c);
    }

    /**
     * 卡片外面的投影。玻璃是浮在页面上的，没有影子就是一坨贴纸。
     * 用十几层很淡的描边堆出柔和扩散，比 setShadowLayer 在硬件画布上更稳。
     */
    private static void drawGlassShadow(android.graphics.Canvas cv, int w, int h, float r, Config c) {
        if (!sBarActive) return;
        sPaint.reset();
        sPaint.setAntiAlias(true);
        sPaint.setStyle(android.graphics.Paint.Style.STROKE);
        int layers = 10;
        for (int i = layers; i >= 1; i--) {
            float g = i * 2.2f;
            sPaint.setStrokeWidth(g * 2f);
            sPaint.setColor(0x06000000);
            sRect.set(-g, -g + g * 0.9f, (float) w + g, (float) h + g + g * 0.9f);
            cv.drawRoundRect(sRect, r + g, r + g, sPaint);
        }
        sPaint.setStyle(android.graphics.Paint.Style.FILL);
    }

    /**
     * 玻璃的"体"：底色、顶部反光、底部内阴影、磨砂颗粒。
     * 这一层画在地址栏文字下面，文字保持原来的亮度。
     */
    private static void drawGlassUnder(android.graphics.Canvas cv, int w, int h, float r, Config c) {
        if (!sBarActive) return;
        if (c.lsp) {
            drawLspBg(cv, w, h);
            return;
        }
        sClipPath.reset();
        sClipPath.addRoundRect(0f, 0f, (float) w, (float) h, r, r,
                android.graphics.Path.Direction.CW);
        cv.save();
        cv.clipPath(sClipPath);

        int base = glassBase(c);
        int alpha = (c.color >>> 24) & 0xFF;
        // 玻璃的透光度。太高会把底下的东西糊死，太低又没有玻璃感。
        // 浅色玻璃要更实一点，不然压不住白底；深色玻璃可以更透。
        int cap = luminance(base) > 170 ? 0x8C : 0x4D;
        if (c.color == 0 || alpha == 0 || alpha >= 240) alpha = cap;
        else if (alpha > cap) alpha = cap;
        // 单行卡整块都落在网页绘制区里，终于可以真的透下去。
        // 透明度压到 33%，底下的正文几乎原样能看见——图标和域名靠各自的反色光晕保证可读。
        if (c.slim && c.safari) alpha = 0x1A;
        if (c.debug && (sGlassLog++ % 40) == 0) {
            XposedBridge.log(ModuleMain.TAG + " 画玻璃 " + w + "x" + h
                    + " r=" + (int) r + " alpha=" + Integer.toHexString(alpha)
                    + " base=" + Integer.toHexString(base));
        }
        sRect.set(0f, 0f, (float) w, (float) h);

        sPaint.reset();
        sPaint.setAntiAlias(true);
        sPaint.setStyle(android.graphics.Paint.Style.FILL);
        sPaint.setShader(null);
        sPaint.setFilterBitmap(true);

        // 0. 先把工具栏上方那块网页的模糊影像垫进来，玻璃才有东西可透
        android.graphics.Bitmap bb = sBarBlur;
        if (bb != null && !bb.isRecycled() && w > 0 && h > 0) {
            android.graphics.Rect si = new android.graphics.Rect(0, 0, bb.getWidth(), bb.getHeight());
            android.graphics.Rect di = new android.graphics.Rect(0, 0, w, h);
            cv.drawBitmap(bb, si, di, sPaint);
        }

        sPaint.setColor((alpha << 24) | (base & 0x00FFFFFF));
        cv.drawRect(sRect, sPaint);

        if (sGlossW != w || sGlossH != h) {
            sGlossW = w;
            sGlossH = h;
            boolean pale = luminance(base) > 170;
            // 顶部：光从上方射进厚玻璃，贴边最亮，往下迅速衰减。
            // 只占上沿一小段，中间必须留白，否则整张卡就是一坨灰雾。
            sGlossTop = new android.graphics.LinearGradient(0f, 0f, 0f, h * 0.09f,
                    pale ? 0x30FFFFFF : 0x58FFFFFF, 0x00FFFFFF, android.graphics.Shader.TileMode.CLAMP);
            // 中段：玻璃越厚光程越长，中间反而比两端沉半点，纵向才有"体积"
            sGlossMid = new android.graphics.LinearGradient(0f, h * 0.30f, 0f, h * 0.80f,
                    0x00000000, pale ? 0x0A000000 : 0x28000000, android.graphics.Shader.TileMode.CLAMP);
            // 底部：页面/桌面把光反上来，下沿再亮一线——镜片感就来自这里
            sGlossBottom = new android.graphics.LinearGradient(0f, h * 0.88f, 0f, (float) h,
                    0x00FFFFFF, pale ? 0x26FFFFFF : 0x38FFFFFF, android.graphics.Shader.TileMode.CLAMP);
        }
        sPaint.setShader(sGlossTop);
        cv.drawRect(sRect, sPaint);
        sPaint.setShader(sGlossMid);
        cv.drawRect(sRect, sPaint);
        sPaint.setShader(sGlossBottom);
        cv.drawRect(sRect, sPaint);

        // 磨砂颗粒
        ensureNoise();
        if (sNoise != null) {
            sPaint.setShader(sNoise);
            cv.drawRect(sRect, sPaint);
        }
        sPaint.setShader(null);

        cv.restore();
    }

    /**
     * 玻璃的"边"：一圈亮边 + 顶部那道折光。
     * 这一层压在文字上面，但只碰到边缘几个像素，不影响地址栏可读性。
     */
    private static void drawGlassOver(android.graphics.Canvas cv, int w, int h, float r, Config c) {
        if (c.lsp) {
            drawLspLabels(cv, w, h, c);
            return;
        }
        int base = glassBase(c);
        sClipPath.reset();
        sClipPath.addRoundRect(0f, 0f, (float) w, (float) h, r, r,
                android.graphics.Path.Direction.CW);
        cv.save();
        cv.clipPath(sClipPath);

        sPaint.reset();
        sPaint.setAntiAlias(true);
        boolean pale = luminance(base) > 170;
        // Safari 悬浮卡：边缘永远是玻璃切边的白，不能跟着卡片基色走。
        // （基色是恒定浅灰白，跟着它走会在深色网页上画成黑边，看着"没有折射"。）
        if (c.slim && c.safari) pale = false;

        // ① 切边：玻璃被"切开"的那一刀，必须细、锐、亮。
        //    厚度的感觉来自这条切边 + 下面那圈暗壁，不是几道平行线；
        //    平行线画多了眼睛会读成描边，反而像贴纸。
        float rb = Math.max(8f, h * 0.16f);
        sPaint.setStyle(android.graphics.Paint.Style.STROKE);
        sPaint.setStrokeWidth(2.4f);
        sPaint.setColor(pale ? 0x30000000 : 0x9CFFFFFF);
        sRect.set(1.4f, 1.4f, (float) w - 1.4f, (float) h - 1.4f);
        cv.drawRoundRect(sRect, Math.max(0f, r - 1.4f), Math.max(0f, r - 1.4f), sPaint);

        // ② 色散：厚玻璃边缘会把光拆开，外侧偏冷、内侧偏暖。
        //    细到几乎看不见，但正是它让边缘不像"贴上去的描边"。
        float cw = Math.max(1.2f, h * 0.006f);
        sPaint.setStrokeWidth(cw);
        sPaint.setColor(0x1E9FD4FF);
        sRect.set(cw / 2f, cw / 2f, (float) w - cw / 2f, (float) h - cw / 2f);
        cv.drawRoundRect(sRect, Math.max(0f, r - cw / 2f), Math.max(0f, r - cw / 2f), sPaint);
        sPaint.setColor(0x14FFD9A8);
        sRect.set(rb * 0.7f, rb * 0.7f, (float) w - rb * 0.7f, (float) h - rb * 0.7f);
        float rrw = Math.max(0f, r - rb * 0.7f);
        cv.drawRoundRect(sRect, rrw, rrw, sPaint);

        // ③ 内壁：边缘往里沉下去一圈暗，玻璃才有"碗"的凹感。
        //    这一圈是整块材质看起来有实体、不是一张膜的关键。
        float iw = Math.max(4f, h * 0.018f);
        sPaint.setStrokeWidth(iw);
        sPaint.setColor(pale ? 0x1C000000 : 0x30000000);
        sRect.set(rb, rb, (float) w - rb, (float) h - rb);
        float ri = Math.max(0f, r - rb);
        cv.drawRoundRect(sRect, ri, ri, sPaint);

        sPaint.setStyle(android.graphics.Paint.Style.FILL);

        // 顶部那道窄高光：液态玻璃最关键的一笔，
        // 像玻璃边缘把光折回来，没有它就是一坨磨砂塑料。
        float hi = Math.max(2f, h * 0.010f);
        sPaint.setShader(new android.graphics.LinearGradient(
                0f, 0f, 0f, hi * 3f,
                pale ? 0x59FFFFFF : 0xC0FFFFFF, 0x00FFFFFF,
                android.graphics.Shader.TileMode.CLAMP));
        cv.drawRect(0f, 0f, (float) w, hi * 3f, sPaint);
        sPaint.setShader(null);

        // 下沿回光：和顶部呼应，玻璃才有"两面都在反光"的实体感
        sPaint.setShader(new android.graphics.LinearGradient(
                0f, h - hi * 3.4f, 0f, (float) h,
                0x00FFFFFF, pale ? 0x3CFFFFFF : 0x66FFFFFF,
                android.graphics.Shader.TileMode.CLAMP));
        cv.drawRect(0f, h - hi * 3.4f, (float) w, (float) h, sPaint);
        sPaint.setShader(null);

        cv.restore();
    }

    // ------------------------------------------------------------ LSPosed 管理器式底栏

    /** 手势条那一截的高度，画小字时要把这块让开。 */
    static int sLspGesture;

    /** 底：整条不透明表面色 + 顶边一条极淡分隔线，和上面的网页分干净。 */
    private static void drawLspBg(android.graphics.Canvas cv, int w, int h) {
        cv.drawColor(0xFF1D1B20);
        sPaint.reset();
        sPaint.setAntiAlias(true);
        sPaint.setColor(0x1FFFFFFF);
        cv.drawRect(0f, 0f, (float) w, 1.5f, sPaint);
    }

    /**
     * 图标底下那排小字。LSPosed 管理器（Material 3 底栏）就是这个结构：
     * 图标在上、标签在下，选中项整组换色。
     * 小字位置不猜——直接跟着 Chrome 自己那四个控件的中心走。
     */
    private static void drawLspLabels(android.graphics.Canvas cv, int w, int h, Config c) {
        android.content.res.Resources res = sRes;
        if (res == null) return;
        int d = (int) res.getDisplayMetrics().density;
        View ctrl = sActiveCtrl;

        String[] names = {"首页", "地址", "标签页", "更多"};
        String[] ids = {"home_button", "location_bar", "tab_switcher_button", "menu_button"};
        int[] cx = new int[4];
        boolean[] hit = new boolean[4];
        int[] base = new int[2];
        if (ctrl != null) ctrl.getLocationOnScreen(base);
        for (int i = 0; i < 4; i++) {
            View v = ctrl == null ? null : find(ctrl, res, ids[i]);
            if (v != null && v.getWidth() > 0 && v.getVisibility() == View.VISIBLE) {
                int[] loc = new int[2];
                v.getLocationOnScreen(loc);
                cx[i] = loc[0] - base[0] + v.getWidth() / 2;
                hit[i] = true;
            }
        }
        // 兜底：某个控件找不到就按四等分排，至少不会挤成一坨
        for (int i = 0; i < 4; i++) {
            if (!hit[i]) cx[i] = (int) (w * (0.125f + 0.25f * i));
        }

        float y = (float) h - sLspGesture - 8f * d;
        sPaint.reset();
        sPaint.setAntiAlias(true);
        sPaint.setTextAlign(android.graphics.Paint.Align.CENTER);
        sPaint.setTypeface(android.graphics.Typeface.DEFAULT);
        sPaint.setTextSize(10f * d);
        sPaint.setColor(0xFFCAC4D0);
        for (int i = 0; i < 4; i++) cv.drawText(names[i], (float) cx[i], y, sPaint);
    }

    /**
     * 工具栏底色直接画在 Canvas 上：Chrome 的 Drawable / tint 再怎么改也盖不住这一层。
     */
    static void installPainter() {
        try {
            de.robv.android.xposed.XposedBridge.hookAllMethods(android.view.ViewGroup.class, "dispatchDraw",
                    new de.robv.android.xposed.XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            // 底色要在子视图之前铺，否则像 Safari 两行卡这种不透明度很高的底
                            // 会把地址栏文字整片盖住（子视图先画、我们后画）。
                            paintBarLayer(p, true);
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            // 亮边/折光压在内容上面，只碰到边缘几个像素
                            paintBarLayer(p, false);
                        }

                        });
            de.robv.android.xposed.XposedBridge.log(ModuleMain.TAG + ": 已挂工具栏底色绘制");
        } catch (Throwable t) {
            de.robv.android.xposed.XposedBridge.log(ModuleMain.TAG + ": 挂底色绘制失败 " + t);
        }
        // Chrome 只要一刷主题/换页，就会把工具栏那几层的实心底再设回来，
        // 事后 setBackground(null) 永远慢一拍，玻璃刚透出来又被盖回去。
        // 这里直接从源头吞掉：接管期间不给这几层设背景。
        try {
            de.robv.android.xposed.XC_MethodHook swallow = new de.robv.android.xposed.XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object o = p.thisObject;
                        if (!(o instanceof View)) return;
                        if (!sBarActive) return;
                        int id = ((View) o).getId();
                        if (id == 0) return;
                        if (id == sIdCtrl || id == sIdBarContainer || id == sIdToolbar
                                || id == sIdLocationBar || id == sIdUrlBar) {
                            p.setResult(null);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            };
            de.robv.android.xposed.XposedBridge.hookAllMethods(android.view.View.class,
                    "setBackground", swallow);
            de.robv.android.xposed.XposedBridge.hookAllMethods(android.view.View.class,
                    "setBackgroundDrawable", swallow);
            de.robv.android.xposed.XposedBridge.hookAllMethods(android.view.View.class,
                    "setBackgroundColor", swallow);
            de.robv.android.xposed.XposedBridge.log(ModuleMain.TAG + ": 已拦工具栏设底");
        } catch (Throwable t) {
            de.robv.android.xposed.XposedBridge.log(ModuleMain.TAG + ": 拦设底失败 " + t);
        }
        // 玻璃是浅色的，Chrome 却在每次主题刷新时把字和图标再刷回白色，一眼看过去就"糊"。
        // 直接接管：接管期间工具栏子树里的任何 setTextColor / setImageTintList 都改成卡上的前景色。
        try {
            de.robv.android.xposed.XC_MethodHook tint = new de.robv.android.xposed.XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object o = p.thisObject;
                        if (!(o instanceof View)) return;
                        if (!sBarActive) return;
                        if (!inBarTree((View) o)) return;
                        if (p.args == null || p.args.length != 1) return;
                        Object a = p.args[0];
                        if (a instanceof Integer) {
                            p.args[0] = Integer.valueOf(sBarTextColor);
                        } else if (a instanceof android.content.res.ColorStateList) {
                            p.args[0] = android.content.res.ColorStateList.valueOf(sBarTextColor);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            };
            de.robv.android.xposed.XposedBridge.hookAllMethods(android.widget.TextView.class,
                    "setTextColor", tint);
            de.robv.android.xposed.XposedBridge.hookAllMethods(android.widget.ImageView.class,
                    "setImageTintList", tint);
            de.robv.android.xposed.XposedBridge.log(ModuleMain.TAG + ": 已接管工具栏前景色");
        } catch (Throwable t) {
            de.robv.android.xposed.XposedBridge.log(ModuleMain.TAG + ": 接管前景色失败 " + t);
        }
    }

    /**
     * 玻璃分两层画：
     *   体（底色/反光/颗粒）在子视图之前画，地址栏文字保持原亮度；
     *   边（亮边/顶部折光）在子视图之后画，压在文字上只碰边缘几个像素。
     */
    private static void paintBarLayer(de.robv.android.xposed.XC_MethodHook.MethodHookParam p, boolean under) {
        try {
            Object o = p.thisObject;
            if (!(o instanceof View)) return;
            View v = (View) o;
            if (!sBarActive) return;
            if (sRedrawing) return;
            if (!isBarLayer(v)) return;
            if (sActiveCtrl != null && v != sActiveCtrl) return;
            // control_container / toolbar_container / toolbar 是三兄弟套娃，
            // 三层都上色会在卡片外面再套一圈，正是"两个底栏重叠"的来源。
            // 只让最内层的 control_container 上色，其余保持透明。
            if (v.getId() != sIdCtrl) return;
            Config c = Config.load();
            int fill = barFill(c);
            if (fill == 0 && !c.isGlass()) return;
            if (!(p.args[0] instanceof android.graphics.Canvas)) return;
            android.graphics.Canvas cv = (android.graphics.Canvas) p.args[0];
            int w = v.getWidth(), h = v.getHeight();
            if (w <= 0 || h <= 0) return;
            float r = barRadiusPx(v, c);
            int dx = 0, dy = 0;
            if (p.args.length == 3 && p.args[1] instanceof ViewGroup) {
                ViewGroup par = (ViewGroup) p.args[1];
                dx = v.getLeft() - par.getScrollX() + Math.round(v.getTranslationX());
                dy = v.getTop() - par.getScrollY() + Math.round(v.getTranslationY());
            }
            cv.save();
            if (dx != 0 || dy != 0) cv.translate(dx, dy);
            // 玻璃必须画在 after：Chrome 的工具栏底是本层子树画出来的，
            // 画在 before 会被它整块盖掉（历史"怎么调都不透"就是这个原因）。
            if (under) {
                cv.restore();
                return;
            }
            if (c.isGlass()) {
                drawGlassUnder(cv, w, h, r, c);
                if ((c.slim && c.safari) || c.lsp) redrawBarContent(v, cv);
                drawGlassOver(cv, w, h, r, c);
            } else if (fill != 0) {
                if (r > 0f) {
                    sClipPath.reset();
                    sClipPath.addRoundRect(0f, 0f, (float) w, (float) h, r, r,
                            android.graphics.Path.Direction.CW);
                    cv.clipPath(sClipPath);
                }
                cv.drawColor(fill);
            }
            cv.restore();
        } catch (Throwable ignored) {
        }
    }

    private static boolean sRedrawing;

    /**
     * 只让 "当前正在用的那一条" 参与绘制。
     * Chrome 在地址栏编辑、切页、进标签切换器时会再造出同 id 的工具栏实例，
     * 老的实例如果还留着 alpha=1，就会出现"原生黑条 + 我们画的玻璃"叠在一起，
     * 或者两个玻璃上下叠着——用户说的"两个底栏重叠"就是这么来的。
     */
    static View sActiveCtrl;
    static String sSceneWhy = "";

    private static void collectCtrls(View v, java.util.ArrayList<View> out, int depth) {
        if (v == null || depth > 14) return;
        if (sIdCtrl != 0 && v.getId() == sIdCtrl) out.add(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectCtrls(g.getChildAt(i), out, depth + 1);
        }
    }

    /**
     * 一个窗口里可能同时挂着好几条 control_container。挑最靠下、真正有尺寸的那条接管，
     * 其余全部按透明处理，保证屏幕上永远只有一条底栏。
     */
    static View pickBarCtrl(android.content.res.Resources res, View root) {
        if (sIdCtrl == 0 && res != null) {
            sIdCtrl = res.getIdentifier("control_container", "id", "com.android.chrome");
        }
        java.util.ArrayList<View> list = new java.util.ArrayList<>();
        collectCtrls(root, list, 0);
        if (list.isEmpty()) return null;
        View best = null;
        int bestY = Integer.MIN_VALUE;
        for (int i = 0; i < list.size(); i++) {
            View v = list.get(i);
            if (v.getWidth() <= 0 || v.getHeight() <= 0) continue;
            int[] l = new int[2];
            v.getLocationOnScreen(l);
            if (l[1] > bestY) {
                bestY = l[1];
                best = v;
            }
        }
        if (best == null) best = list.get(0);
        for (int i = 0; i < list.size(); i++) {
            View v = list.get(i);
            if (v != best && v.getAlpha() != 0f) v.setAlpha(0f);
        }
        if (sDbgLog && list.size() > 1) {
            XposedBridge.log(ModuleMain.TAG + " 底栏实例 " + list.size() + " 条，接管 y=" + bestY);
        }
        return best;
    }

    /** 场景切回原生时，把所有实例都放回可见，别留下被我们压透明的残渣。 */
    static void showAllCtrls(View root) {
        java.util.ArrayList<View> list = new java.util.ArrayList<>();
        collectCtrls(root, list, 0);
        for (int i = 0; i < list.size(); i++) {
            View v = list.get(i);
            if (v.getAlpha() != 1f) v.setAlpha(1f);
        }
        sActiveCtrl = null;
    }

    /**
     * Chrome 的工具栏已经被按到 alpha=0（底跟着一起消失），内容子 View 单独重绘一遍，
     * 叠在玻璃之上。控件本身没搬走，点击命中区还在原位，所以行为和原生一致。
     */
    private static void redrawBarContent(View ctrl, android.graphics.Canvas cv) {
        View tb = findByIdDeep(ctrl, sIdToolbar, 0);
        if (tb == null || !(tb instanceof ViewGroup)) return;
        sRedrawing = true;
        try {
            int[] base = new int[2];
            ctrl.getLocationInWindow(base);
            android.view.ViewGroup g = (android.view.ViewGroup) tb;
            for (int i = 0; i < g.getChildCount(); i++) {
                View ch = g.getChildAt(i);
                if (ch.getVisibility() != View.VISIBLE) continue;
                int[] pos = new int[2];
                ch.getLocationInWindow(pos);
                cv.save();
                cv.translate(pos[0] - base[0], pos[1] - base[1]);
                ch.draw(cv);
                cv.restore();
            }
        } catch (Throwable ignored) {
        } finally {
            sRedrawing = false;
        }
    }

    private static View findByIdDeep(View v, int id, int depth) {
        if (v == null || id == 0 || depth > 6) return null;
        if (v.getId() == id) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findByIdDeep(g.getChildAt(i), id, depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    private static boolean sPillDumped;
    private static int sPaintLog;

    private static String resName(View v) {
        try {
            if (v.getId() != View.NO_ID) {
                return v.getResources().getResourceEntryName(v.getId());
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static void dumpPill(View v) {
        if (sPillDumped || !Config.load().debug) return;
        int n = (v instanceof ViewGroup) ? ((ViewGroup) v).getChildCount() : -1;
        if (n <= 0) return;
        sPillDumped = true;
        try {
            XposedBridge.log(ModuleMain.TAG + " 胶囊 "
                    + v.getClass().getName() + " " + v.getWidth() + "x" + v.getHeight()
                    + " bg=" + (v.getBackground() == null ? "null" : v.getBackground().getClass().getSimpleName())
                    + " fg=" + (v.getForeground() == null ? "null" : v.getForeground().getClass().getSimpleName())
                    + " wnd=" + v.willNotDraw()
                    + " elev=" + v.getElevation());
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    View ch = g.getChildAt(i);
                    XposedBridge.log(ModuleMain.TAG + "   子[" + i + "] " + ch.getClass().getSimpleName()
                            + " id=" + resName(ch) + " " + ch.getWidth() + "x" + ch.getHeight()
                            + " vis=" + ch.getVisibility()
                            + " bg=" + (ch.getBackground() == null ? "null" : ch.getBackground().getClass().getSimpleName())
                            + " fg=" + (ch.getForeground() == null ? "null" : ch.getForeground().getClass().getSimpleName()));
                }
            }
        } catch (Throwable t) {
        }
    }

    private static final android.graphics.Paint sPillPaint =
            new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
    private static boolean sPillHooked;
    private static java.lang.ref.WeakReference<View> sPillTarget;

    /**
     * 地址栏那条深色胶囊是 Chrome 自己在 onDraw 里画的（不是 View 背景，setBackground 盖不住），
     * 悬浮/玻璃卡下它会像"第二个底栏"一样嵌在卡片中间。
     * 这里直接把这一个 View 的 onDraw 跳掉：胶囊不画，地址栏文字和图标是子 View，照常显示，
     * 于是整条底栏就是一块完整的玻璃。
     */
    private static void installPillCover(View locationBar) {
        if (locationBar == null) return;
        sPillTarget = new java.lang.ref.WeakReference<>(locationBar);
        // 胶囊的绘制来源有三种可能：background / foreground / onDraw。
        // 之前只清了 background 没除干净，这里一次性全掐掉。
        if (Config.load().isFloating()) {
            try {
                locationBar.setWillNotDraw(true);
                locationBar.setForeground(null);
                locationBar.setBackground(null);
                locationBar.setElevation(0f);
            } catch (Throwable ignore) {
            }
        }
        dumpPill(locationBar);
        installDrawSkip(locationBar);
    }

    // 玻璃卡要透出背后的网页，工具栏自己那层不透明底色就必须停笔。
    // 这些底色是 Chrome 在 onDraw 里直接画到 Canvas 上的，改背景色盖不住。
    private static final java.util.WeakHashMap<View, Boolean> sSkipDraw = new java.util.WeakHashMap<>();
    private static final java.util.HashSet<String> sSkipHooked = new java.util.HashSet<>();

    private static void installDrawSkip(View target) {
        if (target == null) return;
        sSkipDraw.put(target, Boolean.TRUE);
        Class<?> k = target.getClass();
        try {
            while (k != null && k != android.view.View.class) {
                String cn = k.getName();
                if (!sSkipHooked.add(cn)) {
                    k = k.getSuperclass();
                    continue;
                }
                int n = 0;
                for (final java.lang.reflect.Method m : k.getDeclaredMethods()) {
                    if (!"onDraw".equals(m.getName()) || m.getParameterCount() != 1) continue;
                    de.robv.android.xposed.XposedBridge.hookMethod(m,
                            new de.robv.android.xposed.XC_MethodReplacement() {
                                @Override
                                protected Object replaceHookedMethod(MethodHookParam p) {
                                    try {
                                        if (p.thisObject instanceof View
                                                && sSkipDraw.containsKey((View) p.thisObject)
                                                && Config.load().isFloating()) {
                                            return null;
                                        }
                                        return de.robv.android.xposed.XposedBridge
                                                .invokeOriginalMethod(m, p.thisObject, p.args);
                                    } catch (Throwable e) {
                                        return null;
                                    }
                                }
                            });
                    n++;
                }
                de.robv.android.xposed.XposedBridge.log(ModuleMain.TAG
                        + ": 停笔 onDraw " + k.getSimpleName() + " x" + n);
                k = k.getSuperclass();
            }
        } catch (Throwable t) {
            de.robv.android.xposed.XposedBridge.log(ModuleMain.TAG + ": 接管 onDraw 失败 " + t);
        }
    }

    private static void restoreBar(View v) {
        if (v == null) return;
        android.graphics.drawable.Drawable.ConstantState cs = ORIG_BG.get(v);
        if (cs != null) v.setBackground(cs.newDrawable());
    }

    private static void setHeight(View v, int px) {
        if (v == null) return;
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp == null || lp.height == px) return;
        lp.height = px;
        v.setLayoutParams(lp);
    }

    private static void setMargins(View v, int l, int t, int r, int b) {
        if (v == null) return;
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (!(lp instanceof ViewGroup.MarginLayoutParams)) {
            if (!sMarginWarned) {
                sMarginWarned = true;
                XposedBridge.log(ModuleMain.TAG + ": margin 不生效，view=" + v.getClass().getSimpleName()
                        + " lp=" + (lp == null ? "null" : lp.getClass().getName())
                        + " parent=" + (v.getParent() == null ? "null" : v.getParent().getClass().getName()));
            }
            return;
        }
        ViewGroup.MarginLayoutParams m = (ViewGroup.MarginLayoutParams) lp;
        if (m.leftMargin == l && m.topMargin == t && m.rightMargin == r && m.bottomMargin == b) return;
        m.setMargins(l, t, r, b);
        v.setLayoutParams(m);
    }

    private static void setBottomPadding(View v, int px) {
        int[] orig = ORIG_PADDING.get(v);
        if (orig == null) {
            orig = new int[]{v.getPaddingLeft(), v.getPaddingTop(),
                    v.getPaddingRight(), v.getPaddingBottom()};
            ORIG_PADDING.put(v, orig);
        }
        if (v.getPaddingBottom() == orig[3] + px) return;
        v.setPadding(orig[0], orig[1], orig[2], orig[3] + px);
    }

    /** 在 View 树里找真正承载网页画面（Surface）的那一层。 */
    private static View findWebSurface(View v) {
        if (v == null) return null;
        String cn = v.getClass().getName();
        if (cn.contains("ContentViewRenderView") || cn.contains("RenderWidgetHostView")) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findWebSurface(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }

    private static void restorePadding(View v) {
        int[] orig = ORIG_PADDING.get(v);
        if (orig == null) return;
        if (v.getPaddingLeft() == orig[0] && v.getPaddingTop() == orig[1]
                && v.getPaddingRight() == orig[2] && v.getPaddingBottom() == orig[3]) return;
        v.setPadding(orig[0], orig[1], orig[2], orig[3]);
    }

    /** 把网页视图加高，让它铺到屏幕最底，这样工具栏背后也有网页内容可透。 */
    private static void extendWebToBottom(View v, int extra) {
        try {
            int h = v.getHeight();
            if (h <= 0) {
                XposedBridge.log(ModuleMain.TAG + " 网页视图还没量好尺寸，稍后再放开");
                v.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        extendWebToBottom(v, extra);
                    }
                }, 500);
                return;
            }
            Integer base = WEB_BASE_H.get(v);
            if (base == null) {
                base = Integer.valueOf(h);
                WEB_BASE_H.put(v, base);
            }
            int target = base.intValue() + extra;
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (lp.height == target) return;
            lp.height = target;
            v.setLayoutParams(lp);
            ViewGroup parent = v.getParent() instanceof ViewGroup ? (ViewGroup) v.getParent() : null;
            if (parent != null) {
                parent.setClipChildren(false);
                parent.setClipToPadding(false);
            }
            XposedBridge.log(ModuleMain.TAG + " 网页视图 " + base + " -> " + target + "px 铺到底");
        } catch (Throwable t) {
            XposedBridge.log(ModuleMain.TAG + " 放开网页视图失败: " + t);
        }
    }

    private static void applyUrlTextSize(View root, Resources res, Config c) {
        View v = find(root, res, "url_bar");
        if (!(v instanceof TextView)) return;
        TextView tv = (TextView) v;
        Integer orig = ORIG_TEXT_SIZE.get(tv);
        if (orig == null) {
            orig = (int) tv.getTextSize();
            ORIG_TEXT_SIZE.put(tv, orig);
        }
        if (c.urlSp > 0) {
            int px = (int) (c.urlSp * root.getResources().getDisplayMetrics().scaledDensity + 0.5f);
            if (Math.abs(tv.getTextSize() - px) > 1f) tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, px);
        } else if (Math.abs(tv.getTextSize() - orig) > 1f) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, orig);
        }
        // 地址文字上面压着一层玻璃，原色会被压暗成灰；
        // 直接给纯白，压完仍是浅灰白，读得清。
        if (c.isGlass()) {
            if (ORIG_TEXT_COLOR.get(tv) == null) {
                ORIG_TEXT_COLOR.put(tv, Integer.valueOf(tv.getCurrentTextColor()));
            }
            if (tv.getCurrentTextColor() != 0xFFFFFFFF) tv.setTextColor(0xFFFFFFFF);
        } else {
            Integer oc = ORIG_TEXT_COLOR.get(tv);
            if (oc != null && tv.getCurrentTextColor() != oc.intValue()) tv.setTextColor(oc.intValue());
        }
    }

    /** 把这个 View（含父类）身上所有 Drawable 类型的成员清成 null。 */
    private static void killAllDrawables(View v) {
        if (v == null) return;
        Class<?> k = v.getClass();
        while (k != null && k != Object.class) {
            for (java.lang.reflect.Field f : k.getDeclaredFields()) {
                if (!android.graphics.drawable.Drawable.class.isAssignableFrom(f.getType())) continue;
                try {
                    f.setAccessible(true);
                    f.set(v, null);
                } catch (Throwable ignored) {
                }
            }
            k = k.getSuperclass();
        }
    }

    /** 把 Toolbar 系 View 里那些"onDraw 里自己画背景"的成员 drawable 清掉。 */
    private static void dumpBars(View root, Resources res, View keep) {
        int ic = id(res, "control_container");
        int itc = id(res, "toolbar_container");
        int it = id(res, "toolbar");
        StringBuilder sb = new StringBuilder("底栏实例：");
        java.util.ArrayDeque<View> q = new java.util.ArrayDeque<>();
        q.add(root);
        int n = 0;
        while (!q.isEmpty() && n < 60) {
            View v = q.poll();
            n++;
            int vid = v.getId();
            if (vid == ic || vid == itc || vid == it) {
                int[] l = new int[2];
                v.getLocationOnScreen(l);
                sb.append("\n  ").append(v.getClass().getSimpleName())
                        .append(" id=").append(vid == ic ? "control_container"
                                : vid == itc ? "toolbar_container" : "toolbar")
                        .append(" y=").append(l[1]).append("..").append(l[1] + v.getHeight())
                        .append(" h=").append(v.getHeight())
                        .append(" a=").append(v.getAlpha())
                        .append(v == keep ? " [接管]" : "");
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) q.add(g.getChildAt(i));
            }
        }
        XposedBridge.log(ModuleMain.TAG + " " + sb);
    }

    private static void killToolbarBackground(View v) {
        if (v == null) return;
        String[] names = {"mToolbarBackground", "mToolbarBackgroundDrawable",
                "mHairlineDrawable", "mToolbarShadow"};
        Class<?> k = v.getClass();
        while (k != null && k != View.class) {
            for (String n : names) {
                try {
                    java.lang.reflect.Field f = k.getDeclaredField(n);
                    f.setAccessible(true);
                    f.set(v, null);
                } catch (Throwable ignored) {
                }
            }
            k = k.getSuperclass();
        }
    }

    private static void clearBg(View root, Resources res, String name) {
        View v = find(root, res, name);
        if (v == null) return;
        try {
            v.setBackground(null);
        } catch (Throwable ignored) {
        }
    }

    private static void autoTint(View root, Resources res, int bgColor) {
        boolean light = luminance(bgColor) > 170;
        int fg = light ? 0xFF202124 : 0xFFFFFFFF;
        tintIds(root, res, fg, "url_bar", "home_button", "optional_toolbar_button",
                "tab_switcher_button", "menu_button", "location_bar_status_icon");
    }

    private static void tintIds(View root, Resources res, int color, String... names) {
        for (String n : names) {
            View v = find(root, res, n);
            if (v == null) continue;
            if (v instanceof TextView) {
                ((TextView) v).setTextColor(color);
            } else if (v instanceof ImageView) {
                ((ImageView) v).setColorFilter(color);
            }
        }
    }

    static int dp(View v, int value) {
        return (int) (v.getResources().getDisplayMetrics().density * value + 0.5f);
    }

    static double luminance(int color) {
        return 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color);
    }

    /** 顶部工具栏场景（新标签页）下把改过的东西还原，保持 Chrome 原样。 */
    /**
     * 巡检：Chrome 的 control_container 会在「顶部工具栏」和「底部工具栏」两种布局之间
     * 来回切（新标签页/切标签页都会跳）。只在生命周期里 apply 一次的话，一旦切过去
     * 就再没人把它拉回来——表现就是"底栏莫名其妙不见了"或者"变回原样"。
     * 这里每 0.7s 看一次位置，连续两次确认后才切换，避免被滚动动画误伤。
     */
    private static java.lang.ref.WeakReference<Activity> sWatchAct;
    private static java.lang.ref.WeakReference<View> sWatchCtrl;
    private static volatile boolean sWatching;
    private static int sWatchTopCount;
    private static int sWatchLog;
    private static boolean sDbgLog;
    private static int sTickLog;
    private static final android.os.Handler sWatchH =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private static final Runnable sWatchRun = new Runnable() {
        public void run() {
            if (!sWatching) return;
            try {
                Activity a = sWatchAct == null ? null : sWatchAct.get();
                View ctrl = sWatchCtrl == null ? null : sWatchCtrl.get();
                if (sDbgLog && sTickLog++ < 5) {
                    XposedBridge.log(ModuleMain.TAG + " 巡检 tick a=" + (a != null)
                            + " ctrl=" + (ctrl != null)
                            + " att=" + (ctrl != null && ctrl.isAttachedToWindow()));
                }
                if (a == null) {
                    sWatching = false;
                    return;
                }
                // 前台换到另一个 Chrome Activity（从后台恢复、开了新窗口）时，
                // 巡检得跟着搬过去，否则会一直盯着后台那个已经没人看的窗口打转，
                // 表现就是"底栏忽然变回原生，怎么都不改回来"。
                try {
                    Activity cur = UiHooks.findChromeActivity();
                    if (cur != null && cur != a) {
                        sWatchAct = new java.lang.ref.WeakReference<>(cur);
                        sBarActive = false;
                        sSceneHidden = false;
                        if (sDbgLog) {
                            XposedBridge.log(ModuleMain.TAG + " 巡检转到前台 " + cur.getClass().getSimpleName());
                        }
                        apply(cur);
                        sWatchH.postDelayed(this, 500);
                        return;
                    }
                } catch (Throwable ignored) {
                }
                // Chrome 换页/切标签会把 control_container 整个换掉，旧的脱离窗口。
                // 这时不能停巡检，得重新从视图树里把新的捞出来，不然就再没人接管了。
                if (ctrl == null || !ctrl.isAttachedToWindow()) {
                    View droot = a.getWindow().getDecorView();
                    View nc = find(droot, droot.getResources(), "control_container");
                    if (nc == null || !nc.isAttachedToWindow()) {
                        sWatchH.postDelayed(this, 700);
                        return;
                    }
                    ctrl = nc;
                    sWatchCtrl = new java.lang.ref.WeakReference<>(ctrl);
                    sBarActive = false;
                    sWatchTopCount = 0;
                    if (sDbgLog) XposedBridge.log(ModuleMain.TAG + " 巡检换到新底栏实例");
                }
                // 整窗上移之后 Chrome 会重排并换一条新的底栏实例，
                    // 旧实例还在窗口里但已经没人看，必须立刻转过去，
                    // 否则屏幕上就是"原生一条 + 玻璃一条"。
                    if (sBarActive) {
                        View picked = pickBarCtrl(ctrl.getResources(), a.getWindow().getDecorView());
                        if (picked != null && picked != sActiveCtrl) {
                            sActiveCtrl = picked;
                            sWatchCtrl = new java.lang.ref.WeakReference<>(picked);
                            sBarActive = false;
                            if (sDbgLog) XposedBridge.log(ModuleMain.TAG + " 底栏实例被重建，重新接管");
                            apply(a);
                            sWatchH.postDelayed(this, 350);
                            return;
                        }
                    }
                    int[] loc = new int[2];
                ctrl.getLocationOnScreen(loc);
                ensureImmersive(a);
                int screenH = ctrl.getResources().getDisplayMetrics().heightPixels;
                if (sDbgLog && (sWatchLog++ % 6) == 0) {
                    View row = sSafariRow;
                    int[] rl = new int[2];
                    if (row != null) row.getLocationOnScreen(rl);
                    XposedBridge.log(ModuleMain.TAG + " 现状 ctrl y=" + loc[1]
                            + " h=" + ctrl.getHeight() + " w=" + ctrl.getWidth()
                            + " ty=" + (int) ctrl.getTranslationY()
                            + " a=" + ctrl.getAlpha() + " vis=" + ctrl.getVisibility()
                            + " active=" + sBarActive + " hidden=" + sBarHidden
                            + " row=" + (row == null ? "null" : (rl[1] + ".." + (rl[1] + row.getHeight())
                            + " vis=" + row.getVisibility())));
                }
                boolean atTop = loc[1] > 8 && loc[1] < screenH / 3;
                if (atTop) {
                    sWatchTopCount++;
                    if (sBarActive && sWatchTopCount >= 2) {
                        Config cc = Config.load();
                        if (cc.slim && cc.safari) {
                            // Safari 式：首页顶部工具栏也按住不放，直接平移回底部
                            pinByTranslation(ctrl, dp(ctrl, 22) + navGestureInset(ctrl));
                        } else {
                            View root = a.getWindow().getDecorView();
                            android.content.res.Resources res = root.getResources();
                            Integer bh = BASE_H.get(ctrl);
                            restoreNativeBar(ctrl, find(root, res, "toolbar_container"),
                                    find(root, res, "toolbar"), bh == null ? 0 : bh);
                        }
                        sWatchTopCount = 0;
                    }
                } else {
                    sWatchTopCount = 0;
                    // 网页画布高度会被 Chrome 按"视口"改回去，每拍补一次，
                    // 不然卡片下面又会露出那条窗口底色。
                    if (sWebFillView != null && sWebFillView.isAttachedToWindow() && sWebTargetH > 0) {
                        try {
                            android.view.ViewGroup.LayoutParams wlp = sWebFillView.getLayoutParams();
                            if (wlp != null && wlp.height > 0 && wlp.height < sWebTargetH) {
                                wlp.height = sWebTargetH;
                                sWebFillView.setLayoutParams(wlp);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    // 收起来的底栏要有回来的路：新页面往往是复用同一条工具栏，
                    // 页面已经滚到顶部却等不到"往回翻"的动作，底栏就一直不见。
                    if (!sSceneHidden && sBarHidden && sPollView != null && sPollView.isAttachedToWindow()) {
                        try {
                            if (scrollOffsetOf(sPollView) <= 0) {
                                showBar(ctrl);
                                sLastOffset = Integer.MIN_VALUE;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    // 场景判断：设置页/标签切换器/键盘弹出/全屏视频，本来就不该有这条底栏。
                    // 和滚动收起分开记状态，场景一结束立刻放回来。
                    int mode = sceneHideMode(a, a.getWindow().getDecorView(), ctrl);
                    if (mode != 0) {
                        if (!sSceneHidden) {
                            sSceneHidden = true;
                            View droot2 = a.getWindow().getDecorView();
                            android.content.res.Resources r2 = droot2.getResources();
                            if (mode == 1) {
                                java.util.ArrayList<View> all2 = new java.util.ArrayList<>();
                                collectCtrls(droot2, all2, 0);
                                for (int i = 0; i < all2.size(); i++) {
                                    View vv = all2.get(i);
                                    Integer bh2 = BASE_H.get(vv);
                                    restoreNativeBar(vv, find(droot2, r2, "toolbar_container"),
                                            find(droot2, r2, "toolbar"), bh2 == null ? 0 : bh2);
                                }
                                sActiveCtrl = null;
                            } else {
                                hideBar(ctrl);
                            }
                            if (sDbgLog) XposedBridge.log(ModuleMain.TAG + " 场景不适合(mode=" + mode + ")，收回底栏");
                        }
                    } else if (sSceneHidden) {
                        sSceneHidden = false;
                        sBarActive = false;
                        showBar(ctrl);
                        sLastOffset = Integer.MIN_VALUE;
                        apply(a);
                        if (sDbgLog) XposedBridge.log(ModuleMain.TAG + " 回到网页，放回底栏");
                    }
                    if (!sBarActive) apply(a);
                }
                sWatchH.postDelayed(this, 700);
            } catch (Throwable t) {
                XposedBridge.log(ModuleMain.TAG + " 巡检异常 " + t);
                sWatching = false;
            }
        }
    };

    private static int sDumpedChain;

    private static boolean sForceBottom;
    private static View sWebFillView;
    /** 因为"当前不是浏览网页的场景"而收起的底栏，和滚动收起分开记，场景结束才放回来。 */
    private static boolean sSceneHidden;

    /**
     * 不是所有时候都该有这条悬浮底栏。返回 0 = 正常显示，1 = 还原成 Chrome 原生
     * （那些页面 Chrome 自己有一套工具栏，压掉就没法操作了），2 = 整条收起。
     *   1：Chrome 自己的页面（设置、书签、历史、下载、翻译）、标签切换器；
     *   2：软键盘弹出（地址栏编辑、页内输入框）、真全屏（网页视频、游戏）。
     */
    static int sceneHideMode(Activity a, View root, View ctrl) {
        sSceneWhy = "";
        try {
            if (a == null) {
                sSceneWhy = "无 Activity";
                return 1;
            }
            String cn = a.getClass().getName().toLowerCase(java.util.Locale.ROOT);
            if (cn.contains("settings") || cn.contains("bookmark") || cn.contains("history")
                    || cn.contains("download") || cn.contains("recenttab")
                    || cn.contains("translate") || cn.contains("webview")
                    || cn.contains("customtab")) {
                sSceneWhy = "Chrome 页面 " + cn;
                return 1;
            }
            if (root == null) return 0;
            // Chrome 自己已经把工具栏收起来了（网页视频全屏、沉浸式滚动、页面全屏）：
            // 它藏的时候就说明这一刻不该有工具栏，我们跟着藏就行，不用等用户去发现。
            try {
                android.content.res.Resources rr = root.getResources();
                // 只认我们自己这条链上的 toolbar：Chrome 顶部还有一个同名 toolbar，
                // 拿错了就会把"顶部工具栏藏起来"误判成"该隐藏底栏"。
                int tbId = rr.getIdentifier("toolbar", "id", "com.android.chrome");
                View tb = (ctrl != null && tbId != 0) ? ctrl.findViewById(tbId) : null;
                if (tb != null) {
                    if (tb.getVisibility() != View.VISIBLE) {
                        sSceneWhy = "原生工具栏隐藏 vis=" + tb.getVisibility();
                        return 2;
                    }
                    int[] tp = new int[2];
                    tb.getLocationOnScreen(tp);
                    if (tb.getHeight() > 0 && (tp[1] + tb.getHeight() <= 8 || tp[1] >= root.getHeight())) {
                        sSceneWhy = "原生工具栏移出屏幕 y=" + tp[1];
                        return 2;
                    }
                }
            } catch (Throwable ignored) {
            }
            // 系统级全屏（视频播放器、游戏、HTML 全屏 API）
            try {
                int vis = root.getSystemUiVisibility();
                if ((vis & (View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)) != 0) {
                    sSceneWhy = "系统全屏 vis=" + vis;
                    return 2;
                }
            } catch (Throwable ignored) {
            }
            try {
                android.content.res.Resources r = root.getResources();
                int id = r.getIdentifier("tab_switcher_view_holder", "id", "com.android.chrome");
                if (id != 0) {
                    View sw = root.findViewById(id);
                    if (sw != null && sw.isShown() && sw.getWidth() > 0) {
                        sSceneWhy = "标签切换器 w=" + sw.getWidth();
                        return 1;
                    }
                }
            } catch (Throwable ignored) {
            }
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                try {
                    android.view.WindowInsets wi = root.getRootWindowInsets();
                    if (wi != null && wi.getInsets(android.view.WindowInsets.Type.ime()).bottom > 0) {
                        // 键盘弹出多半是在编辑地址栏/页内输入框。这时候把整条挪走会连输入框一起
                        // 挪没了，只能还原成 Chrome 原生那条，让键盘和输入框正常配合。
                        sSceneWhy = "键盘 " + wi.getInsets(android.view.WindowInsets.Type.ime()).bottom;
                        return 1;
                    }
                } catch (Throwable ignored) {
                }
            }
            try {
                int flags = a.getWindow().getAttributes().flags;
                if ((flags & android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN) != 0) {
                    sSceneWhy = "全屏";
                    return 2;
                }
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /** 把整条工具栏平移到底部悬浮位（用于首页那套由 Behavior 摆到顶上的工具栏）。 */
    static void pinByTranslation(View ctrl, int bottomGap) {
        try {
            int h = ctrl.getHeight();
            if (h <= 0) return;
            int[] loc = new int[2];
            ctrl.getLocationOnScreen(loc);
            int screenH = ctrl.getResources().getDisplayMetrics().heightPixels;
            int desired = screenH - h - bottomGap;
            int off = desired - loc[1];
            if (Math.abs(off) > 3) {
                ctrl.setTranslationY(ctrl.getTranslationY() + off);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 把网页容器往上顶一个状态栏高度，并把高度补齐，让网页真的画到状态栏下面。
     * 高度用 tag 记原始值（Chrome 会重新 layout，累加会把容器越撑越高）。
     */
    private static final int TAG_BASE_H = 0x0C4001;

    private static boolean sInsetHooked;
    private static int sInsetHit;
    private static View sInsetDecor;

    /**
     * 状态栏沉浸的正路：Chrome 拿到的 WindowInsets 里如果还带着状态栏高度，
     * 它就会给内容留出那一条，网页永远画不到状态栏下面——这就是"状态栏不沉浸"。
     * 这里把分发给窗口内容的 statusBars inset 直接抹成 0，Chrome 就认为没有状态栏，
     * 网页自然铺满到屏幕最顶上。真实高度我们自己用 getRootWindowInsets 另取，不受影响。
     */
    static void killStatusInset(View decor) {
        if (decor == null) return;
        sInsetDecor = decor.getRootView();
        if (sInsetHooked) return;
        sInsetHooked = true;
        try {
            if (android.os.Build.VERSION.SDK_INT < 30) return;
            de.robv.android.xposed.XC_MethodHook h = new de.robv.android.xposed.XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        // 不限定具体实例：Chrome 的 decor 可能被替换，只要在
                        // Chrome 进程内分发 statusBars inset，就统一抹平。
                        if (!(p.args[0] instanceof android.view.WindowInsets)) return;
                        android.view.WindowInsets in = (android.view.WindowInsets) p.args[0];
                        if (in.getInsets(android.view.WindowInsets.Type.statusBars()).top == 0) return;
                        if (sInsetHit++ < 3) {
                            de.robv.android.xposed.XposedBridge.log(ModuleMain.TAG
                                    + " 抹inset 命中 " + p.thisObject.getClass().getName()
                                    + " top=" + in.getInsets(android.view.WindowInsets.Type.statusBars()).top);
                        }
                        android.view.WindowInsets.Builder b = new android.view.WindowInsets.Builder(in);
                        b.setInsets(android.view.WindowInsets.Type.statusBars(),
                                android.graphics.Insets.NONE);
                        p.args[0] = b.build();
                    } catch (Throwable ignored) {
                    }
                }
            };
            de.robv.android.xposed.XposedBridge.hookAllMethods(View.class, "onApplyWindowInsets", h);
            de.robv.android.xposed.XposedBridge.hookAllMethods(ViewGroup.class, "onApplyWindowInsets", h);
            // 真正往下分发 insets 的入口是 dispatchApplyWindowInsets：
            // DecorView 自己会重写它，只 hook onApplyWindowInsets 会漏掉这一层。
            de.robv.android.xposed.XposedBridge.hookAllMethods(View.class,
                    "dispatchApplyWindowInsets", h);
            de.robv.android.xposed.XposedBridge.hookAllMethods(android.view.ViewGroup.class,
                    "dispatchApplyWindowInsets", h);
            // Chrome 自己会不停地把窗口的系统栏参数改回去（状态栏刷成主题色、
            // 去掉 LAYOUT_FULLSCREEN），所以这两处也要按住，不然"沉浸"只能维持一帧。
            de.robv.android.xposed.XC_MethodHook uiHook = new de.robv.android.xposed.XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (!(p.thisObject instanceof View)) return;
                        View v = (View) p.thisObject;
                        if (v != sInsetDecor) return;
                        int val = (Integer) p.args[0];
                        p.args[0] = val | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
                    } catch (Throwable ignored) {
                    }
                }
            };
            de.robv.android.xposed.XposedBridge.hookAllMethods(View.class, "setSystemUiVisibility", uiHook);
            de.robv.android.xposed.XC_MethodHook colorHook = new de.robv.android.xposed.XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        int c0 = (Integer) p.args[0];
                        if (c0 != android.graphics.Color.TRANSPARENT) p.args[0] = android.graphics.Color.TRANSPARENT;
                    } catch (Throwable ignored) {
                    }
                }
            };
            de.robv.android.xposed.XposedBridge.hookAllMethods(android.view.Window.class,
                    "setStatusBarColor", colorHook);
            de.robv.android.xposed.XposedBridge.hookAllMethods(android.view.Window.class,
                    "setNavigationBarColor", colorHook);
        } catch (Throwable t) {
            XposedBridge.log(ModuleMain.TAG + " 抹状态栏 inset 失败 " + t);
        }
    }

    private static View sShiftView;
    private static int sShiftSb;
    private static boolean sShiftHooked;
    /** 整窗上移是否生效：生效时网页容器自己别再上移（否则双重上移会错位） */
    private static boolean sWindowShifted;
    /** 底栏的静止基准位移：上移/隐藏动画都以它为 0 点 */
    private static float sBarBase;

    /**
     * 状态栏真沉浸：把窗口内容（android.R.id.content）整体上移一个状态栏高度，
     * 高度同时补同样多。这样网页 Surface 才真的画到状态栏下面，
     * 而不是"状态栏透明了，露出的却是 Chrome 的窗口底色"。
     * Chrome 每帧都会重新 layout 把它抹回去，所以在 View.layout 之后重来一次。
     */
    static void ensureWindowShift(final View root, final int sb) {
        if (root == null || sb <= 0) return;
        try {
            final View c = root.findViewById(android.R.id.content);
            if (c == null) return;
            sShiftView = c;
            sShiftSb = sb;
            if (c.getTranslationY() != 0f) c.setTranslationY(0f);
            if (!sShiftHooked) {
                sShiftHooked = true;
                java.lang.reflect.Method m = View.class.getDeclaredMethod("layout",
                        int.class, int.class, int.class, int.class);
                de.robv.android.xposed.XposedBridge.hookMethod(m,
                        new de.robv.android.xposed.XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam p) {
                                try {
                                    Object oo = p.thisObject;
                                    if (oo != sShiftView || sShiftSb <= 0) return;
                                    if (sInLayoutFix) return;
                                    View w = (View) oo;
                                    int l = (Integer) p.args[0];
                                    int t = (Integer) p.args[1];
                                    int r = (Integer) p.args[2];
                                    int b = (Integer) p.args[3];
                                    if (t == -sShiftSb) return;
                                    sInLayoutFix = true;
                                    try {
                                        // 上移 sb，底边不动 = 高度多出 sb，整屏内容刚好铺满
                                        w.layout(l, t - sShiftSb, r, b);
                                    } finally {
                                        sInLayoutFix = false;
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                        });
                XposedBridge.log(ModuleMain.TAG + " 已挂整窗上移（状态栏沉浸）");
            }
        } catch (Throwable t) {
            XposedBridge.log(ModuleMain.TAG + " 整窗上移失败 " + t);
        }
    }

    static void applyWebTop(final View web, final int sb) {
        if (web == null) return;
        try {
            sWebTopTarget = web;
            // 顶部上移关闭：Chrome 的 Surface 位置会把它盖掉，还会把底边带歪（底部黑带）。
            // 这里只负责把网页容器高度补到整屏，底栏背后才有网页可透。
            sWebTopSb = 0;
            // 网页容器自己那层的 translation 挪不动 Surface（Chrome 每次 layout 又抹回 0），
            // 所以这里只负责把网页高度补到整屏；真正把内容顶到状态栏下面的是 ensureWindowShift。
            sWebTargetH = web.getResources().getDisplayMetrics().heightPixels + sb;
            if (web.getTranslationY() != 0f) web.setTranslationY(0f);
            // Chrome 每次 layout 都会把 translationY 抹回 0（它自己用这个值做工具栏视差），
            // 所以在 View.layout 之后补一次。只比引用，开销可接受。
            if (!sLayoutHooked) {
                sLayoutHooked = true;
                try {
                    java.lang.reflect.Method m = View.class.getDeclaredMethod("layout",
                            int.class, int.class, int.class, int.class);
                    de.robv.android.xposed.XposedBridge.hookMethod(m,
                            new de.robv.android.xposed.XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam p) {
                                    try {
                                        Object oo = p.thisObject;
                                        if (!(oo instanceof View)) return;
                                        View w = (View) oo;
                                        // 网页画布：顶边往状态栏里再顶一格，底边不动。
                                        // 这样网页 Surface 从 y=0 开始画，状态栏不再是窗口底色，
                                        // 而底边一点没动，底栏背后该有的网页还在。
                                        if (w == sWebSurfaceHost && sSurfaceTopSb > 0 && !sInLayoutFix) {
                                            int t0 = (Integer) p.args[1];
                                            if (t0 >= 0 && t0 < sSurfaceTopSb * 2) {
                                                sInLayoutFix = true;
                                                try {
                                                    w.layout((Integer) p.args[0], t0 - sSurfaceTopSb,
                                                            (Integer) p.args[2], (Integer) p.args[3]);
                                                } finally {
                                                    sInLayoutFix = false;
                                                }
                                            }
                                            return;
                                        }
                                        boolean want = false;
                                        for (int i = 0; i < sFillTargets.size(); i++) {
                                            if (sFillTargets.get(i) == w) {
                                                want = true;
                                                break;
                                            }
                                        }
                                        if (!want) {
                                            // 网页容器整体上移一个状态栏高度（用 layout 而不是 translation，
                                            // Surface 才会真的跟着动），底边不动 = 高度多出 sb，
                                            // 这样网页才能画到状态栏下面，而不是露出一条窗口底色。
                                            if (w == sWebTopTarget && sWebTopSb > 0 && !sWindowShifted && !sInLayoutFix) {
                                                int wt0 = (Integer) p.args[1];
                                                if (wt0 > -sWebTopSb + 1) {
                                                    sInLayoutFix = true;
                                                    try {
                                                        w.layout((Integer) p.args[0], wt0 - sWebTopSb,
                                                                (Integer) p.args[2], (Integer) p.args[3]);
                                                    } finally {
                                                        sInLayoutFix = false;
                                                    }
                                                }
                                            }
                                            return;
                                        }
                                        int wl = (Integer) p.args[0];
                                        int wt = (Integer) p.args[1];
                                        int wr = (Integer) p.args[2];
                                        int wb = (Integer) p.args[3];
                                        // 网页视口高度是 Chrome 按"屏幕高 - 工具栏"算的，改 LayoutParams
                                        // 下一帧就被覆盖；只能在 layout 之后把底边直接拉到底，
                                        // Surface 才会跟着变大，底栏背后才有网页可透。
                                        if (!sInLayoutFix && sWebTargetH > 0 && wb < wt + sWebTargetH) {
                                            sInLayoutFix = true;
                                            try {
                                                w.layout(wl, wt, wr, wt + sWebTargetH);
                                            } catch (Throwable ignored) {
                                            } finally {
                                                sInLayoutFix = false;
                                            }
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                }
                            });
                    XposedBridge.log(ModuleMain.TAG + " 已挂 View.layout 补位");
                } catch (Throwable t) {
                    XposedBridge.log(ModuleMain.TAG + " hook View.layout 失败 " + t);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static View sWebTopTarget;
    private static int sWebTopSb;
    private static int sWebTargetH;
    private static boolean sLayoutHooked;
    private static boolean sInLayoutFix;
    /** 需要被强制铺到屏幕底的那几层：holder / contentview / CompositorView / 视口 FrameLayout。 */
    private static final java.util.ArrayList<View> sFillTargets = new java.util.ArrayList<>();

    /** 网页画布宿主（CompositorView）：它顶边压在状态栏下面，是"状态栏不沉浸"的最后一层。 */
    private static View sWebSurfaceHost;
    private static int sSurfaceTopSb;

    /** 网页真正的 SurfaceView：整窗上移后它也跟着上移，底边就缺一条，得把 buffer 补高。 */
    private static android.view.SurfaceView sWebSurface;
    private static boolean sSurfaceHooked;

    /** 直接跟 Chrome 要当前网页的主题色（拿不到就返回 0）。 */
    private static int sThemeLog;

    static int chromeThemeColor(Activity a) {
        try {
            java.lang.reflect.Method m = null;
            Class<?> cls = a.getClass();
            while (cls != null && m == null) {
                try {
                    m = cls.getDeclaredMethod("getTabModelSelector");
                } catch (Throwable ignored) {
                }
                cls = cls.getSuperclass();
            }
            if (m == null) return 0;
            m.setAccessible(true);
            Object sel = m.invoke(a);
            if (sel == null) return 0;
            Object tab = sel.getClass().getMethod("getCurrentTab").invoke(sel);
            if (tab == null) return 0;
            Object v = tab.getClass().getMethod("getThemeColor").invoke(tab);
            return v instanceof Integer ? (Integer) v : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    static void hookSurfaceFix() {
        if (sSurfaceHooked) return;
        sSurfaceHooked = true;
        try {
            java.lang.reflect.Method[] ms = android.view.SurfaceView.class.getDeclaredMethods();
            for (int i = 0; i < ms.length; i++) {
                final java.lang.reflect.Method m = ms[i];
                if (!"setFixedSize".equals(m.getName())) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length != 2 || pt[0] != int.class || pt[1] != int.class) continue;
                de.robv.android.xposed.XposedBridge.hookMethod(m,
                        new de.robv.android.xposed.XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam p) {
                                try {
                                    if (sWebSurface == null || p.thisObject != sWebSurface) return;
                                    if (!sWindowShifted || sShiftSb <= 0) return;
                                    int h = (Integer) p.args[1];
                                    if (h < sShiftSb) return;
                                    p.args[1] = h + sShiftSb;
                                } catch (Throwable ignored) {
                                }
                            }
                        });
            }
            XposedBridge.log(ModuleMain.TAG + " 已挂 Surface 高度补偿");
        } catch (Throwable t) {
            XposedBridge.log(ModuleMain.TAG + " 挂 Surface 补偿失败 " + t);
        }
    }

    static void fillToBottom(View v) {
        if (v == null) return;
        for (int i = 0; i < sFillTargets.size(); i++) {
            if (sFillTargets.get(i) == v) return;
        }
        if (sFillTargets.size() > 8) sFillTargets.clear();
        sFillTargets.add(v);
    }

    /** 从网页容器一路往上打到窗口根，看是谁在状态栏那一条留了位置。 */
    private static void dumpInsetsChain(View v) {
        int i = 0;
        while (v != null && i++ < 12) {
            String name;
            try {
                name = v.getId() == View.NO_ID ? "-"
                        : v.getResources().getResourceEntryName(v.getId());
            } catch (Throwable t) {
                name = "?";
            }
            int[] l = new int[2];
            v.getLocationOnScreen(l);
            XposedBridge.log(ModuleMain.TAG + " 链[" + i + "] " + v.getClass().getSimpleName()
                    + " id=" + name + " y=" + l[1] + " h=" + v.getHeight()
                    + " pt=" + v.getPaddingTop() + " pb=" + v.getPaddingBottom()
                    + " mt=" + (v.getLayoutParams() instanceof ViewGroup.MarginLayoutParams
                    ? ((ViewGroup.MarginLayoutParams) v.getLayoutParams()).topMargin : -1)
                    + " ty=" + (int) v.getTranslationY());
            if (!(v.getParent() instanceof View)) break;
            v = (View) v.getParent();
        }
    }

    private static void ensureWatch(Activity a, View ctrl) {
        sWatchAct = new java.lang.ref.WeakReference<>(a);
        sWatchCtrl = new java.lang.ref.WeakReference<>(ctrl);
        if (!sWatching) {
            sWatching = true;
            sWatchTopCount = 0;
            sWatchH.removeCallbacks(sWatchRun);
            sWatchH.postDelayed(sWatchRun, 900);
        }
    }

    private static void restoreNativeBar(View ctrl, View tc, View tb, int baseH) {
        try {
            sBarActive = false;
            if (tc != null && tc.getAlpha() != 1f) tc.setAlpha(1f);
            if (tb != null && tb.getAlpha() != 1f) tb.setAlpha(1f);
            if (tc != null && tc.getElevation() != 0f) tc.setElevation(0f);
            if (baseH > 0 && ctrl.getLayoutParams() != null
                    && ctrl.getLayoutParams().height != baseH) {
                setHeight(ctrl, baseH);
            }
            restoreBar(ctrl);
            applyRoundClip(ctrl, 0f);
            removeSafariRow();
            ctrl.setTranslationY(0f);
        } catch (Throwable ignored) {
        }
    }

    /** 摘掉自绘的圆钮行和域名文字。 */
    private static void removeSafariRow() {
        if (sSafariRow != null && sSafariRow.getParent() instanceof ViewGroup) {
            ((ViewGroup) sSafariRow.getParent()).removeView(sSafariRow);
        }
        sSafariRow = null;
        if (sUrlText != null && sUrlText.getParent() instanceof ViewGroup) {
            ((ViewGroup) sUrlText.getParent()).removeView(sUrlText);
        }
        sUrlText = null;
    }

    /** 把底栏容器钉在父容器底部：父是 FrameLayout 系就给 gravity，是线性布局就靠 margin 兜。 */
    private static void pinToBottom(View v, int vm) {
        if (v == null) return;
        try {
            android.view.ViewGroup.LayoutParams raw = v.getLayoutParams();
            if (raw instanceof android.widget.FrameLayout.LayoutParams) {
                android.widget.FrameLayout.LayoutParams flp = (android.widget.FrameLayout.LayoutParams) raw;
                int want = (flp.gravity & android.view.Gravity.HORIZONTAL_GRAVITY_MASK)
                        | android.view.Gravity.BOTTOM;
                if (flp.gravity != want || flp.bottomMargin != vm) {
                    flp.gravity = want;
                    flp.bottomMargin = vm;
                    flp.topMargin = 0;
                    v.setLayoutParams(flp);
                }
            } else if (raw instanceof android.view.ViewGroup.MarginLayoutParams) {
                android.view.ViewGroup.MarginLayoutParams mlp = (android.view.ViewGroup.MarginLayoutParams) raw;
                if (mlp.bottomMargin != vm) {
                    mlp.bottomMargin = vm;
                    v.setLayoutParams(mlp);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void setGone(View root, Resources res, String name, boolean gone) {
        View v = find(root, res, name);
        if (v == null) return;
        int want = gone ? View.GONE : View.VISIBLE;
        if (v.getVisibility() != want) v.setVisibility(want);
    }

    /** 收掉 Chrome 自己的底部图层；不动我们刷的那三个。 */
    private static void setGoneIfNotBar(View root, Resources res, String name) {
        View v = find(root, res, name);
        if (v == null) return;
        int vid = v.getId();
        if (vid != 0) EXTRA_BOTTOM_IDS.add(vid);
        if (vid != 0 && BAR_IDS.contains(vid)) return;
        if (v.getVisibility() != View.GONE) v.setVisibility(View.GONE);
    }

    /** Chrome 自己想把这些底部图层重新显示出来时，hook 里据此再压回 GONE。 */
    static final java.util.Set<Integer> EXTRA_BOTTOM_IDS = new java.util.HashSet<>();

    static boolean isExtraBottomLayer(View v) {
        return v != null && v.getId() != 0 && EXTRA_BOTTOM_IDS.contains(v.getId());
    }

    public static View find(View root, Resources res, String name) {
        int id = id(res, name);
        return id == 0 ? null : root.findViewById(id);
    }

    private static final WeakHashMap<Resources, java.util.HashMap<String, Integer>> ID_CACHE = new WeakHashMap<>();

    public static int id(Resources res, String name) {
        java.util.HashMap<String, Integer> m = ID_CACHE.get(res);
        if (m == null) {
            m = new java.util.HashMap<>();
            ID_CACHE.put(res, m);
        }
        Integer cached = m.get(name);
        if (cached != null) return cached;
        int v = 0;
        try {
            v = res.getIdentifier(name, "id", "com.android.chrome");
        } catch (Throwable ignored) {
        }
        m.put(name, v);
        return v;
    }

    // ---------------------------------------------------------------- Safari 式两行

    /** 把 View 钉在父容器顶部（safari 模式上半行要贴顶） */
    private static void pinTop(View v) {
        if (v == null) return;
        try {
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (lp instanceof android.widget.FrameLayout.LayoutParams) {
                android.widget.FrameLayout.LayoutParams f = (android.widget.FrameLayout.LayoutParams) lp;
                int want = android.view.Gravity.TOP | android.view.Gravity.START;
                if (f.gravity != want) {
                    f.gravity = want;
                    v.setLayoutParams(f);
                }
            } else if (lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams m = (ViewGroup.MarginLayoutParams) lp;
                if (m.topMargin != 0) {
                    m.topMargin = 0;
                    v.setLayoutParams(m);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 右侧那排圆钮的宽度：5 个 38dp 的位置。 */
    private static int safariRowWidth(View v) {
        return dp(v, 190);
    }

    private static void setRightMargin(View v, int r) {
        if (v == null) return;
        try {
            ViewGroup.LayoutParams raw = v.getLayoutParams();
            if (!(raw instanceof ViewGroup.MarginLayoutParams)) return;
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) raw;
            if (mlp.rightMargin == r) return;
            mlp.rightMargin = r;
            v.setLayoutParams(mlp);
        } catch (Throwable ignored) {
        }
    }

    /** Safari 样式时在卡片右侧放一排圆钮；切回普通样式时摘掉。 */
    private static void installSafariRow(View ctrl, Config c, int hPx) {
        try {
            boolean want = c.slim && c.safari;
            if (!want) {
                if (sSafariRow != null && sSafariRow.getParent() instanceof ViewGroup) {
                    ((ViewGroup) sSafariRow.getParent()).removeView(sSafariRow);
                }
                sSafariRow = null;
                if (sUrlText != null && sUrlText.getParent() instanceof ViewGroup) {
                    ((ViewGroup) sUrlText.getParent()).removeView(sUrlText);
                }
                sUrlText = null;
                return;
            }
            if (!(ctrl instanceof ViewGroup)) return;
            ViewGroup g = (ViewGroup) ctrl;
            int rowW = safariRowWidth(ctrl);
            if (sSafariRow == null || sSafariRow.getParent() != g) {
                sSafariRow = new SafariRow(g.getContext());
                ViewGroup.LayoutParams lp;
                if (g instanceof android.widget.FrameLayout) {
                    lp = new android.widget.FrameLayout.LayoutParams(rowW, hPx,
                            android.view.Gravity.END | android.view.Gravity.CENTER_VERTICAL);
                    ((android.widget.FrameLayout.LayoutParams) lp).rightMargin = dp(ctrl, 6);
                } else {
                    lp = new ViewGroup.LayoutParams(rowW, hPx);
                }
                g.addView(sSafariRow, lp);
            } else {
                ViewGroup.LayoutParams lp = sSafariRow.getLayoutParams();
                if (lp != null && (lp.height != hPx || lp.width != rowW)) {
                    lp.height = hPx;
                    lp.width = rowW;
                    sSafariRow.setLayoutParams(lp);
                }
            }
            boolean pale = luminance(glassBase(c)) > 170;
            sSafariRow.setTint(pale ? 0xFF16181C : 0xFFFFFFFF);
            sSafariRow.bringToFront();
            installUrlText(ctrl, c, hPx, rowW);
            // 前进/刷新这两项要等 Chrome 把工具栏装好才知道有没有，先查一次、再补一次
            sSafariRow.setDim(SafariRow.FWD, !hasTarget(1));
            sSafariRow.setDim(SafariRow.RELOAD, !hasTarget(2));
            sSafariRow.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (sSafariRow == null) return;
                    sSafariRow.setDim(SafariRow.FWD, !hasTarget(1));
                    sSafariRow.setDim(SafariRow.RELOAD, !hasTarget(2));
                    if (Config.load().debug) dumpToolbarButtons();
                }
            }, 600);
            if (c.debug) {
                final SafariRow r = sSafariRow;
                r.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        XposedBridge.log(ModuleMain.TAG + " Safari 行 "
                                + r.getWidth() + "x" + r.getHeight() + " top=" + r.getTop()
                                + " 子=" + r.getChildCount() + " vis=" + r.getVisibility()
                                + " 父=" + (r.getParent() == null ? "null"
                                : r.getParent().getClass().getSimpleName()));
                    }
                }, 700);
            }
        } catch (Throwable t) {
            XposedBridge.log(ModuleMain.TAG + " Safari 行失败 " + t);
        }
    }

    /** 把 SafariRow 上的一次点击转发给 Chrome 自己的对应按钮；Chrome 没有的走替代路径。 */
    static void tapChrome(int kind) {
        try {
            if (sRoot == null || sRes == null) return;
            switch (kind) {
                case 0: // 后退：直接走网页导航栈，比模拟返回键可靠
                    if (!nav(0)) {
                        if (!clickFirst("back_button")) goBack();
                    }
                    return;
                case 1: // 前进
                    if (!nav(1)) clickFirst("forward_button");
                    return;
                case 2: // 刷新
                    if (!nav(2)) clickFirst("reload_button", "stop_button", "refresh_button");
                    return;
                case 3: // 新建标签
                    {
                        if (newTab()) return;
                        View v = findInToolbarButtons("new_tab");
                        if (v == null) v = toolbarButtonAt(0);
                        // optional_toolbar_button_container 本身不可点，真正的按钮在它里面
                        if (v != null && !v.isClickable()) v = clickableIn(v, 0);
                        if (v != null) v.performClick();
                    }
                    return;
                case 4: // 标签切换
                    {
                        View v = findInToolbarButtons("tab_switcher");
                        if (v == null) v = toolbarButtonAt(1);
                        if (v != null) v.performClick();
                    }
                    return;
                case 5: // 地址栏
                    clickFirst("url_bar", "location_bar");
                    return;
                default:
            }
        } catch (Throwable t) {
            XposedBridge.log(ModuleMain.TAG + " 转发点击失败 " + t);
        }
    }

    /**
     * 后退 / 前进 / 刷新：Chrome for Android 的工具栏里根本没有这些按钮，
     * 找控件必然落空，点了自然"没反应"。这里直接走到当前标签页的网页导航栈：
     * Activity → Tab → WebContents → NavigationController.goBack/goForward，刷新用 WebContents.reload。
     */
    private static java.lang.ref.WeakReference<Object> sWebContents;

    /** ModuleMain 在 Chrome 调 Tab.getWebContents() 时把结果递进来。 */
    static void rememberWebContents(Object wc) {
        sWebContents = new java.lang.ref.WeakReference<>(wc);
    }

    private static boolean nav(int kind) {
        Object wc = sWebContents == null ? null : sWebContents.get();
        if (wc == null) {
            Activity a = act();
            if (a == null) {
                if (sDbgLog) XposedBridge.log(ModuleMain.TAG + " 导航失败：拿不到 Activity");
                return false;
            }
            Object tab = call(a, "getActivityTab");
            if (tab == null) {
                Object sel = call(a, "getTabModelSelector");
                if (sel != null) tab = call(sel, "getCurrentTab");
            }
            if (tab != null) wc = call(tab, "getWebContents");
        }
        if (wc == null) {
            if (sDbgLog) XposedBridge.log(ModuleMain.TAG + " 导航失败：没有 WebContents");
            return false;
        }
        if (kind == 2) {
            boolean ok = callOk(wc, "reload");
            if (sDbgLog) XposedBridge.log(ModuleMain.TAG + " 刷新 " + ok);
            return ok;
        }
        Object nc = call(wc, "getNavigationController");
        if (nc == null) {
            if (sDbgLog) XposedBridge.log(ModuleMain.TAG + " 导航失败：没有 NavigationController");
            return false;
        }
        boolean ok = callOk(nc, kind == 0 ? "goBack" : "goForward");
        if (sDbgLog) XposedBridge.log(ModuleMain.TAG + (kind == 0 ? " 后退 " : " 前进 ") + ok);
        return ok;
    }

    /** 新建标签页：走 Chrome 自己的 TabCreator.launchNTP()。 */
    private static boolean newTab() {
        Activity a = act();
        if (a == null) return false;
        Object creator = call(a, "getTabCreator", false);
        if (creator == null) {
            Object sel = call(a, "getTabModelSelector");
            if (sel != null) {
                Object model = call(sel, "getCurrentModel");
                if (model != null) creator = call(model, "getTabCreator", false);
            }
        }
        if (creator == null) return false;
        boolean ok = callOk(creator, "launchNTP");
        if (sDbgLog) XposedBridge.log(ModuleMain.TAG + " 新建标签 " + ok);
        return ok;
    }

    private static Activity act() {
        try {
            if (sRoot == null) return null;
            android.content.Context ctx = sRoot.getContext();
            while (ctx instanceof android.content.ContextWrapper) {
                if (ctx instanceof Activity) return (Activity) ctx;
                android.content.Context base = ((android.content.ContextWrapper) ctx).getBaseContext();
                if (base == ctx) break;
                ctx = base;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean sCallOk;

    /** 反射调无参或定参方法，沿父类链找（Chrome 内部类多半是包私有或混淆）。 */
    private static Object call(Object o, String name, Object... args) {
        sCallOk = false;
        if (o == null) return null;
        Class<?> c = o.getClass();
        while (c != null) {
            java.lang.reflect.Method[] ms = c.getDeclaredMethods();
            for (java.lang.reflect.Method m : ms) {
                if (!m.getName().equals(name)) continue;
                if (m.getParameterTypes().length != args.length) continue;
                try {
                    m.setAccessible(true);
                    Object r = m.invoke(o, args);
                    sCallOk = true;
                    return r;
                } catch (Throwable ignored) {
                    // 参数不匹配就继续找同名重载
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private static boolean callOk(Object o, String name, Object... args) {
        call(o, name, args);
        return sCallOk;
    }

    /** 在 toolbar_buttons 这一排里按资源名找按钮（Chrome 各版本 id 名不一样）。 */
    private static View findInToolbarButtons(String keyword) {
        View tb = find(sRoot, sRes, "toolbar_buttons");
        if (!(tb instanceof ViewGroup)) return null;
        ViewGroup g = (ViewGroup) tb;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            String n = null;
            try {
                n = sRes.getResourceEntryName(c.getId());
            } catch (Throwable ignored) {
            }
            if (n != null && n.contains(keyword)
                    && c.getVisibility() == View.VISIBLE) {
                return c;
            }
        }
        return null;
    }

    private static View toolbarButtonAt(int index) {
        View tb = find(sRoot, sRes, "toolbar_buttons");
        if (!(tb instanceof ViewGroup)) return null;
        ViewGroup g = (ViewGroup) tb;
        if (index < 0 || index >= g.getChildCount()) return null;
        View c = g.getChildAt(index);
        return c.getVisibility() == View.VISIBLE ? c : null;
    }

    /** 在容器里往下找一个真正可点的子孙。 */
    private static View clickableIn(View v, int depth) {
        if (v == null || depth > 5) return null;
        if (v.isClickable() && v.getVisibility() == View.VISIBLE) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = clickableIn(g.getChildAt(i), depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** 调试：把 toolbar_buttons 里的按钮逐个列出来，方便确认这一版 Chrome 的 id。 */
    static void dumpToolbarButtons() {
        View tb = find(sRoot, sRes, "toolbar_buttons");
        if (!(tb instanceof ViewGroup)) {
            XposedBridge.log(ModuleMain.TAG + " toolbar_buttons 未找到");
            return;
        }
        ViewGroup g = (ViewGroup) tb;
        StringBuilder sb = new StringBuilder("toolbar_buttons 子=" + g.getChildCount());
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            String n = "?";
            try {
                n = sRes.getResourceEntryName(c.getId());
            } catch (Throwable ignored) {
            }
            sb.append(" [").append(i).append(":").append(n)
                    .append(" clk=").append(c.isClickable() ? 1 : 0)
                    .append(" vis=").append(c.getVisibility()).append("]");
        }
        XposedBridge.log(ModuleMain.TAG + " " + sb);
    }

    /** 点第一个存在的同名控件；找不到（或不可见）返回 false。 */
    private static boolean clickFirst(String... names) {
        if (sRoot == null || sRes == null) return false;
        for (String n : names) {
            View v = find(sRoot, sRes, n);
            if (v == null) continue;
            if (v.getVisibility() != View.VISIBLE) continue;
            v.performClick();
            return true;
        }
        return false;
    }

    /** 某个能力有没有可点的原生控件，没有就在界面上灰显，而不是点了没反应。 */
    static boolean hasTarget(int kind) {
        // 前进/刷新现在通过网页导航栈转发，不再依赖工具栏里有没有对应控件，
        // 所以永远可点，也不会再出现"灰着但点了没反应"。
        switch (kind) {
            case 1:
            case 2:
                return true;
            default:
                return true;
        }
    }

    private static View findVisible(String name) {
        if (sRoot == null || sRes == null) return null;
        View v = find(sRoot, sRes, name);
        return (v != null && v.getVisibility() == View.VISIBLE) ? v : null;
    }

    /** 让页面后退一步：优先调 Activity 的返回，它会走到 Chrome 自己的导航栈。 */
    private static void goBack() {
        try {
            android.content.Context ctx = sRoot.getContext();
            while (ctx instanceof android.content.ContextWrapper) {
                if (ctx instanceof android.app.Activity) {
                    ((android.app.Activity) ctx).onBackPressed();
                    return;
                }
                android.content.Context base = ((android.content.ContextWrapper) ctx).getBaseContext();
                if (base == ctx) break;
                ctx = base;
            }
        } catch (Throwable t) {
            XposedBridge.log(ModuleMain.TAG + " 后退失败 " + t);
        }
    }

    // ---------------------------------------------------------------- 调试

    private static void dumpBgViews(View v, int depth, int count) {
        if (depth > 5 || count > 40) return;
        android.graphics.drawable.Drawable bg = v.getBackground();
        String cid = null;
        try {
            cid = v.getResources().getResourceEntryName(v.getId());
        } catch (Throwable ignored) {
        }
        XposedBridge.log(ModuleMain.TAG + "   v d" + depth + " "
                + v.getClass().getSimpleName() + " id=" + cid
                + " " + v.getWidth() + "x" + v.getHeight()
                + " vis=" + v.getVisibility()
                + " bg=" + (bg == null ? "null" : bg.getClass().getSimpleName())
                + (bg instanceof android.graphics.drawable.ColorDrawable
                ? (" 色=" + Integer.toHexString(((android.graphics.drawable.ColorDrawable) bg).getColor()))
                : ""));
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                dumpBgViews(g.getChildAt(i), depth + 1, count + 1);
            }
        }
    }

    private static void diag(View v, String name) {
        if (v == null) {
            XposedBridge.log(ModuleMain.TAG + " 诊断 " + name + " = null");
            return;
        }
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        android.graphics.drawable.Drawable bg = v.getBackground();
        String bgName = bg == null ? "null" : bg.getClass().getSimpleName();
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        String margin = "";
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams m = (ViewGroup.MarginLayoutParams) lp;
            margin = " margin=" + m.leftMargin + "," + m.topMargin + "," + m.rightMargin + "," + m.bottomMargin;
        }
        XposedBridge.log(ModuleMain.TAG + " 诊断 " + name + " 屏幕位置=" + loc[0] + "," + loc[1]
                + " 尺寸=" + v.getWidth() + "x" + v.getHeight()
                + " lp高=" + (lp == null ? "?" : lp.height)
                + " bg=" + bgName + " clip=" + v.getClipToOutline()
                + " alpha=" + v.getAlpha() + margin);

        if (v.getParent() instanceof ViewGroup) {
            ViewGroup p = (ViewGroup) v.getParent();
            String pid = null;
            try {
                pid = p.getResources().getResourceEntryName(p.getId());
            } catch (Throwable ignored) {
            }
            XposedBridge.log(ModuleMain.TAG + "   父容器 " + p.getClass().getSimpleName()
                    + " id=" + pid + " 子数=" + p.getChildCount());
            for (int i = 0; i < p.getChildCount(); i++) {
                View ch = p.getChildAt(i);
                String cid = null;
                try {
                    cid = ch.getResources().getResourceEntryName(ch.getId());
                } catch (Throwable ignored) {
                }
                android.graphics.drawable.Drawable cbg = ch.getBackground();
                XposedBridge.log(ModuleMain.TAG + "     [" + i + "] " + ch.getClass().getSimpleName()
                        + " id=" + cid + " " + ch.getWidth() + "x" + ch.getHeight()
                        + " vis=" + ch.getVisibility()
                        + " bg=" + (cbg == null ? "null" : cbg.getClass().getSimpleName())
                        + " elev=" + ch.getElevation());
            }
        }
    }

    private static void dump(View v, int depth) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < depth; i++) sb.append("  ");
        String idName = "";
        try {
            if (v.getId() != View.NO_ID) {
                idName = v.getResources().getResourceEntryName(v.getId());
            }
        } catch (Throwable ignored) {
        }
        sb.append(v.getClass().getSimpleName())
                .append(" id=").append(idName)
                .append(" [").append(v.getLeft()).append(',').append(v.getTop())
                .append(',').append(v.getWidth()).append('x').append(v.getHeight()).append(']')
                .append(" vis=").append(v.getVisibility());
        XposedBridge.log(ModuleMain.TAG + "  " + sb);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                dump(g.getChildAt(i), depth + 1);
            }
        }
    }
}