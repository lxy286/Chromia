# Chromia

给 **Android 版 Chrome** 套一层 iOS 26 Safari 式的悬浮界面：圆角胶囊底栏、液态玻璃真透明、滑动自动收起、按场景自动隐藏——而底栏里的图标、地址栏、点击行为全部是 Chrome 原生的，不是自绘控件。

Chromia 是一个 **LSPosed / Vector 模块**，作用于 Chrome 本体，因此 Google 账号登录、同步、扩展、书签全部照旧可用。

> A lightweight LSPosed/Vector module that gives Chrome on Android an iOS 26 Safari–style floating bottom bar: rounded capsule, liquid glass with real transparency, auto-hide on scroll and on non-browsing screens, while every control inside stays a native Chrome view.

![底栏浮在网页之上](preview-liquid-glass-dark.png)

## 效果

- **悬浮圆角胶囊**：底栏不贴屏幕边缘，四周留白，圆角可调。
- **液态玻璃真透明**：不是"半透明遮罩"，是真的能透过底栏看见底下网页的文字和颜色，滚动时内容从玻璃后面走过。
- **内容原生**：图标、地址栏、按钮全部是 Chrome 自己的 View。点击、长按、拖动全部原生行为，不存在"点了没反应"的自绘按钮。
- **滑动收起**：页面向下滚动时底栏滑出屏幕，向上滚动立刻回来；停止滚动后自动归位。
- **场景自动隐藏**：设置页、书签、历史、下载、标签切换器、软键盘弹出、全屏视频这些页面里，底栏不会顶在最上面碍事。
- **无底部黑带**：底栏下方不会出现那层"多出来的黑色"，玻璃下面直接是网页。

## 环境要求

| 项目 | 要求 |
| --- | --- |
| 系统 | Android 10 及以上（minSdk 29，targetSdk 36） |
| 框架 | LSPosed（API 82+）或 Vector |
| 目标应用 | Chrome（`com.android.chrome`），基于 Chrome 158 适配 |
| 权限 | Root / KernelSU，用于给模块授予 `WRITE_SECURE_SETTINGS` |

## 安装

1. 安装 `Chromia-v1.0.0.apk`。
2. 在 LSPosed / Vector 里启用 Chromia，作用域只勾 **Chrome**。
3. 授予写入设置权限（配置通道用 `Settings.Secure`，不写文件、不依赖模块进程常驻）：
   ```
   adb shell pm grant dev.chromia android.permission.WRITE_SECURE_SETTINGS
   ```
4. 强行停止 Chrome 再打开。第一次进入网页后底栏就会出现。

## 配置

打开 Chromia 的设置页调整；也可以直接用 adb 写：

```
adb shell settings put secure chromia_conf "bar_pos=3;bar_height=56;bar_radius=34;scroll_hide=1;slim=1;safari=1"
```

| 键 | 含义 | 取值 |
| --- | --- | --- |
| `bar_pos` | 底栏位置 | `0` 顶部 / `1` 底部贴边 / `2` 底部悬浮 / `3` 液态玻璃悬浮 |
| `bar_height` | 栏高 | dp，默认 `56` |
| `bar_radius` | 圆角 | dp，默认 `0`（跟随系统） |
| `bar_inset` | 左右内缩 | dp |
| `bar_color` | 玻璃/卡片底色 | `#AARRGGBB`，留空跟随主题 |
| `url_text_sp` | 地址文字号 | sp，`0` 不干涉 |
| `content_avoid` | 内容避让底栏 | `0` / `1` |
| `auto_tint` | 按背景亮度自动反色 | `0` / `1` |
| `hide_home` `hide_newtab` `hide_tabswitcher` `hide_lock` `hide_hairline` `hide_progress` | 隐藏对应原生控件 | `0` / `1` |
| `homepage` | 自定义主页 | URL |
| `scroll_hide` | 滚动时收起底栏 | `0` / `1` |
| `slim` | 精简模式：压矮栏高、收紧图标 | `0` / `1` |
| `safari` | Safari 式胶囊排布（配合 `bar_pos=3` 出液态玻璃） | `0` / `1` |
| `debug` | 输出 logcat 诊断日志，标签 `Chromia` | `0` / `1` |

修改后无需重启，Chromia 通过配置变更监听即时生效；个别情况下需要强停 Chrome。

## 实现要点

想改代码的话，这几处是最容易踩坑的地方：

**底栏为什么能"真透明"**
Chrome 的工具栏底色、图标、地址文字画在同一棵子树里。只把底色刷成透明，图标会一起消失；只把整棵子树调透明，底栏就彻底看不见了。Chromia 的做法是：把 `control_container` 和 `toolbar` 的 alpha 归零，在 `dispatchDraw` 的 **after** 阶段画玻璃，再把手里的内容子 View 逐个 `draw()` 到玻璃之上——控件并没有被搬走，所以点击命中区还在原位，行为与原版完全一致。

**为什么会出现"两个底栏重叠"**
Chrome 在地址栏编辑、切标签、从后台恢复时会同时挂好几条 id 相同的 `control_container`。Chromia 用 `pickBarCtrl()` 递归找出最靠下且有尺寸的那一条接管，其余全部 alpha 归零；一旦检测到实例被重建，就作废重来。

**场景判定**
`sceneHideMode()` 返回三态：`0` 正常显示、`1` 还原 Chrome 原生（这些页面需要能点）、`2` 整条收起。键盘弹出必须是 `1` 而不是 `2`，否则输入框会被一起挪走。

## 已知限制

- **状态栏沉浸没有实现**。网页仍然从状态栏下方开始，状态栏那一条是 Chrome 自己的窗口底色。原因：网页由独立 Surface 渲染且高度固定，模块侧拦截 insets、整窗上移、容器上移、直接重定位 Surface 都试过，要么被 Chrome 每帧重置，要么让底部空出一条黑带，代价比收益大。代码里保留了 `Config.STATUS_SHIFT` 这条实验路径，默认关闭。
- 只针对 `com.android.chrome` 适配。Edge、Brave、Cromite 等其他 Chromium 分支未测试。
- 极浅色网页上玻璃卡对比度偏低，建议把 `bar_color` 调深一档。

## 构建

不依赖 Gradle，`build.ps1` 直接走 aapt2 + javac + d8 + zipalign + apksigner：

```powershell
pwsh -File .\build.ps1 -Sdk C:\path\to\sdk -XposedApi C:\path\to\api-82.jar -Version 1.0.0
```

需要 Android SDK（build-tools 36、platform android-36）、JDK 11+、Python（打包 dex 用）。Xposed API 取自 [LSPosed 的 api-82](https://github.com/LSPosed/LSPosed)。`versionCode` 由版本号推导（`1.0.0` → `10000`），也可用 `-VersionCode` 手动指定。

## License

MIT