package dev.chromia;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

/**
 * Safari 式底栏右侧的一排圆钮，自己画图标。
 *
 * 卡片本身几乎是全透明的，图标直接压在网页文字上，纯色线条会和正文糊在一起。
 * 所以每个图标先描一道和主色相反的半透明粗边（光晕），再叠主色，深浅底都能读。
 *
 * 点击不自己实现逻辑，而是把动作转发给 Chrome 里已有的对应按钮（performClick），
 * 这样后退/前进/刷新/新建标签/标签切换的行为和 Chrome 原生完全一致。
 */
public class SafariRow extends LinearLayout {

    static final int BACK = 0;
    static final int FWD = 1;
    static final int RELOAD = 2;
    static final int NEWTAB = 3;
    static final int TABS = 4;

    private int tint = 0xFFFFFFFF;
    private int halo = 0x99000000;
    private final boolean[] dimmed = new boolean[5];

    /** 某个钮对应的能力当前不存在（比如没有前进历史）时画淡，而不是点了毫无反应。 */
    public void setDim(int kind, boolean dim) {
        if (kind < 0 || kind >= dimmed.length) return;
        if (dimmed[kind] == dim) return;
        dimmed[kind] = dim;
        if (kind < getChildCount()) getChildAt(kind).invalidate();
    }

    public SafariRow(Context ctx) {
        super(ctx);
        setOrientation(HORIZONTAL);
        setClipChildren(false);
        setClipToPadding(false);
        for (int i = 0; i < 5; i++) {
            LayoutParams lp = new LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            addView(new Item(ctx, i), lp);
        }
    }

    /** 主色是深色就配白晕，主色是浅色就配黑晕。 */
    public void setTint(int color) {
        tint = color;
        boolean dark = (((color >> 16) & 0xFF) * 299 + ((color >> 8) & 0xFF) * 587
                + (color & 0xFF) * 114) / 1000 < 128;
        halo = dark ? 0xA6FFFFFF : 0x99000000;
        for (int i = 0; i < getChildCount(); i++) getChildAt(i).invalidate();
    }

    private class Item extends View {
        private final int kind;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rf = new RectF();

        Item(Context c, int kind) {
            super(c);
            this.kind = kind;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            setClickable(true);
            setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    UiPatcher.tapChrome(kind);
                }
            });
        }

        @Override
        protected void onDraw(Canvas cv) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float u = Math.min(w, h) * 0.17f;
            float sw = Math.max(2f, u * 0.20f);
            boolean dim = dimmed[kind];
            int hc = dim ? ((halo & 0x00FFFFFF) | 0x33000000) : halo;
            int tc = dim ? ((tint & 0x00FFFFFF) | 0x55000000) : tint;
            p.setColor(hc);
            p.setStrokeWidth(sw * 2.6f);
            stroke(cv, u);
            p.setColor(tc);
            p.setStrokeWidth(sw);
            stroke(cv, u);
        }

        private void stroke(Canvas cv, float u) {
            int w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f;
            path.reset();
            switch (kind) {
                case BACK:
                    path.moveTo(cx + 0.55f * u, cy - 0.75f * u);
                    path.lineTo(cx - 0.55f * u, cy);
                    path.lineTo(cx + 0.55f * u, cy + 0.75f * u);
                    cv.drawPath(path, p);
                    break;
                case FWD:
                    path.moveTo(cx - 0.55f * u, cy - 0.75f * u);
                    path.lineTo(cx + 0.55f * u, cy);
                    path.lineTo(cx - 0.55f * u, cy + 0.75f * u);
                    cv.drawPath(path, p);
                    break;
                case RELOAD: {
                    rf.set(cx - 0.8f * u, cy - 0.8f * u, cx + 0.8f * u, cy + 0.8f * u);
                    cv.drawArc(rf, -55f, 290f, false, p);
                    double a = Math.toRadians(-55f);
                    float ex = cx + 0.8f * u * (float) Math.cos(a);
                    float ey = cy + 0.8f * u * (float) Math.sin(a);
                    path.moveTo(ex - 0.5f * u, ey - 0.1f * u);
                    path.lineTo(ex, ey);
                    path.lineTo(ex + 0.15f * u, ey - 0.6f * u);
                    cv.drawPath(path, p);
                    break;
                }
                case NEWTAB: {
                    rf.set(cx - 0.85f * u, cy - 0.85f * u, cx + 0.85f * u, cy + 0.85f * u);
                    cv.drawRoundRect(rf, 0.28f * u, 0.28f * u, p);
                    path.moveTo(cx, cy - 0.45f * u);
                    path.lineTo(cx, cy + 0.45f * u);
                    path.moveTo(cx - 0.45f * u, cy);
                    path.lineTo(cx + 0.45f * u, cy);
                    cv.drawPath(path, p);
                    break;
                }
                default: {
                    rf.set(cx - 0.62f * u, cy - 0.88f * u, cx + 0.88f * u, cy + 0.32f * u);
                    cv.drawRoundRect(rf, 0.26f * u, 0.26f * u, p);
                    rf.set(cx - 0.88f * u, cy - 0.32f * u, cx + 0.62f * u, cy + 0.88f * u);
                    cv.drawRoundRect(rf, 0.26f * u, 0.26f * u, p);
                    break;
                }
            }
        }
    }
}