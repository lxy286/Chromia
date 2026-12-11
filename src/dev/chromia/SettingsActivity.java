package dev.chromia;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/** 模块设置页：改动即写 Store 并广播给 Chrome，切回 Chrome 立刻生效。 */
public class SettingsActivity extends Activity {

    private LinearLayout root;
    private EditText colorBox;

    @Override
    protected void onCreate(android.os.Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView sv = new ScrollView(this);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        root.setPadding(pad, pad, pad, pad * 2);
        sv.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(sv);

        buildUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        pushConfig();
    }

    // ------------------------------------------------------------ UI

    private void buildUi() {
        TextView title = new TextView(this);
        title.setText("Chromia");
        title.setTextSize(26);
        title.setTypeface(null, Typeface.BOLD);
        root.addView(title);

        root.addView(note("让 Chrome 拥有 Via 式的界面自定义。改完切回 Chrome 立刻生效；"
                + "首次使用请在 LSPosed/Vector 里勾选 Chrome 作用域并重启 Chrome。"));

        // ---------------- 样式
        root.addView(header("工具栏样式"));
        RadioGroup rg = new RadioGroup(this);
        rg.setOrientation(RadioGroup.VERTICAL);
        String[] labels = {"标准（贴合屏幕边缘）", "悬浮卡片（内缩 + 圆角，iOS 风）",
                "液态玻璃（半透明 + 高光，iOS 26 风）"};
        int[] ids = {0, 2, 3};
        for (int i = 0; i < labels.length; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setId(1000 + ids[i]);
            rb.setText(labels[i]);
            rg.addView(rb);
        }
        int cur = getInt(Config.K_POS, 0);
        rg.check(1000 + (cur == 2 ? 2 : cur == 3 ? 3 : 0));
        rg.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                putInt(Config.K_POS, checkedId - 1000);
            }
        });
        root.addView(rg);
        root.addView(note("地址栏在顶部还是底部，用 Chrome 自己的设置（⋮ → 设置 → 地址栏 → 位置）。"
                + "Chrome 158 的顶栏是合成器单独绘制的一层，模块强行位移会留下重影，所以不再搬位置。"));

        // ---------------- 底栏形态（Safari 开关）
        root.addView(header("底栏形态"));
        toggle(Config.K_SLIM, true, "极简底栏（收成右下角一枚小悬浮控件）");
        toggle(Config.K_SAFARI, false,
                "Safari 式两行底栏（地址在上，后退/前进/刷新/新建/标签在下）");
        root.addView(note("开了「Safari 式两行底栏」就是上面 Safari 的样子：一条大圆角玻璃卡，"
                + "上半行地址栏、下半行一排按钮；关掉它、保留「极简底栏」就是右下角那枚小药丸。"
                + "两个都关 = 整条横贯的底栏。改完切回 Chrome 立刻生效。"));

        // ---------------- 尺寸
        root.addView(header("尺寸"));
        seek(Config.K_HEIGHT, 40, 80, 56, "dp", "工具栏高度");
        seek(Config.K_RADIUS, 0, 40, 0, "dp", "圆角半径（悬浮 0 = 24dp，玻璃 0 = 30dp）");
        seek(Config.K_INSET, 0, 24, 0, "dp", "左右内缩");
        seek(Config.K_URL_SP, 0, 22, 0, "sp", "地址栏字号（0 = 不修改）");

        // ---------------- 配色
        root.addView(header("配色"));
        colorBox = new EditText(this);
        colorBox.setHint("#AARRGGBB 或 #RRGGBB，留空 = 不改");
        colorBox.setInputType(InputType.TYPE_CLASS_TEXT);
        colorBox.setText(getStr(Config.K_COLOR, ""));
        colorBox.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                putStr(Config.K_COLOR, s.toString().trim());
            }
        });
        root.addView(colorBox);

        LinearLayout presets = new LinearLayout(this);
        presets.setOrientation(LinearLayout.HORIZONTAL);
        addPreset(presets, "默认", "#00000000");
        addPreset(presets, "卡片", "#F22B2D31");
        addPreset(presets, "白", "#F2FFFFFF");
        root.addView(presets);

        LinearLayout presets2 = new LinearLayout(this);
        presets2.setOrientation(LinearLayout.HORIZONTAL);
        addPreset(presets2, "黑", "#F2000000");
        addPreset(presets2, "蓝", "#FF1E88E5");
        addPreset(presets2, "紫", "#FF7C4DFF");
        addPreset(presets2, "毛玻璃", "#CC2A2B30");
        root.addView(presets2);

        root.addView(note("设了背景色会自动按亮度反色地址栏文字与图标，并隐藏分割线。"));

        // ---------------- 沉浸
        root.addView(header("沉浸与状态栏"));
        toggle(Config.K_IMMERSIVE, true, "沉浸式状态栏（网页延伸到状态栏下，状态栏透明）");
        RadioGroup rgIcon = new RadioGroup(this);
        rgIcon.setOrientation(RadioGroup.HORIZONTAL);
        String[] iconLabels = {"图标自动", "深色图标", "浅色图标"};
        for (int i = 0; i < iconLabels.length; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setId(2000 + i);
            rb.setText(iconLabels[i]);
            rgIcon.addView(rb);
        }
        rgIcon.check(2000 + getInt(Config.K_STATUS_ICONS, 0));
        rgIcon.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                putInt(Config.K_STATUS_ICONS, checkedId - 2000);
            }
        });
        root.addView(rgIcon);
        seek(Config.K_SCRIM, 0, 80, 0, "%", "状态栏压暗（0 = 不压，40 左右最稳）");

        // ---------------- 按钮与细节
        root.addView(header("按钮与细节"));
        toggle(Config.K_HIDE_HOME, false, "隐藏主页按钮");
        toggle(Config.K_HIDE_NEWTAB, false, "隐藏「新建标签页」按钮");
        toggle(Config.K_HIDE_TABSW, false, "隐藏标签数切换按钮（可用菜单里切换）");
        toggle(Config.K_HIDE_LOCK, false, "隐藏地址栏安全锁图标");
        toggle(Config.K_HIDE_HAIRLINE, true, "隐藏工具栏分割线");
        toggle(Config.K_HIDE_PROGRESS, false, "隐藏加载进度条");
        toggle(Config.K_AVOID, true, "网页内容避让（最后一行不被浮起的栏挡住）");
        toggle(Config.K_SCROLL_HIDE, true, "上下滑动时自动收起底栏（往下翻滑走，往回翻滑回）");
        toggle(Config.K_TINT, true, "按背景亮度自动反色文字与图标");

        // ---------------- 主页
        root.addView(header("自定义主页"));
        final EditText home = new EditText(this);
        home.setHint("例如 https://www.bing.com ，留空 = 用 Chrome 默认");
        home.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        home.setText(getStr(Config.K_HOMEPAGE, ""));
        home.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                putStr(Config.K_HOMEPAGE, s.toString().trim());
            }
        });
        root.addView(home);
        root.addView(note("把 chrome-native://newtab 换成你的网址，对「新标签页」生效。"));

        // ---------------- 调试
        root.addView(header("调试"));
        toggle(Config.K_DEBUG, false, "输出控件树到 logcat（标签 Chromia，仅首次）");

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        Button open = new Button(this);
        open.setText("打开 Chrome");
        open.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent i = getPackageManager().getLaunchIntentForPackage(ModuleMain.PKG);
                if (i == null) {
                    toast("没找到 Chrome");
                    return;
                }
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            }
        });
        btnRow.addView(open, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button reset = new Button(this);
        reset.setText("恢复默认");
        reset.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Store.clear(SettingsActivity.this);
                ConfigPusher.push(SettingsActivity.this);
                recreate();
                toast("已恢复默认");
            }
        });
        btnRow.addView(reset, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(btnRow);

        root.addView(note("查看日志：adb logcat -s Chromia"));
    }

    // ------------------------------------------------------------ store helpers

    private int getInt(String k, int def) { return Store.getInt(this, k, def); }
    private boolean getBool(String k, boolean def) { return Store.getBool(this, k, def); }
    private String getStr(String k, String def) { return Store.getStr(this, k, def); }

    private void putInt(String k, int v) { Store.put(this, k, String.valueOf(v)); pushConfig(); }
    private void putBool(String k, boolean v) { Store.put(this, k, v ? "1" : "0"); pushConfig(); }
    private void putStr(String k, String v) { Store.put(this, k, v); pushConfig(); }

    private void pushConfig() {
        ConfigPusher.push(this);
    }

    // ------------------------------------------------------------ widgets

    private TextView header(String t) {
        TextView tv = new TextView(this);
        tv.setText(t);
        tv.setTextSize(17);
        tv.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(20);
        tv.setLayoutParams(lp);
        return tv;
    }

    private TextView note(String t) {
        TextView tv = new TextView(this);
        tv.setText(t);
        tv.setTextSize(12);
        tv.setAlpha(0.65f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        tv.setLayoutParams(lp);
        return tv;
    }

    private void addPreset(LinearLayout row, String name, final String hex) {
        Button b = new Button(this);
        b.setText(name);
        b.setTextSize(11);
        b.setAllCaps(false);
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                colorBox.setText(hex);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = dp(4);
        row.addView(b, lp);
    }

    private void toggle(final String key, boolean def, String title) {
        Switch sw = new Switch(this);
        sw.setText(title);
        sw.setChecked(getBool(key, def));
        sw.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                putBool(key, isChecked);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        root.addView(sw, lp);
    }

    private void seek(final String key, final int min, final int max, int def,
                      final String unit, String title) {
        final TextView label = new TextView(this);
        int cur = getInt(key, def);
        label.setText(title + "：" + cur + unit);
        label.setTextSize(14);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        root.addView(label, lp);

        SeekBar sb = new SeekBar(this);
        sb.setMax(max - min);
        sb.setProgress(cur - min);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int value = min + progress;
                label.setText(title + "：" + value + unit);
                if (fromUser) putInt(key, value);
            }

            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        root.addView(sb);
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}