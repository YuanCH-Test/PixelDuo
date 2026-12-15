# PixelDuo

ColorDuo 的 PixelOS 移植：面向 **PixelOS（Android 17 / API 37，AOSP SystemUI）** 的仿 iPhone Duo 状态栏模块。
基于 [chorusfruit-233/ColorDuo](https://github.com/chorusfruit-233/ColorDuo)（GPL-3.0-only）。

> 本仓库是在 Redmi K40 上运行的**移植 PixelOS（Android 17 / API 37）** 实机验证版本，
> 状态栏、锁屏、下拉面板头部均已适配，充电流光动画正常。

## 与 ColorDuo 的区别

| | ColorDuo | PixelDuo（本仓库） |
| --- | --- | --- |
| 目标系统 | ColorOS 15–17（`com.oplus.*` 类） | PixelOS / AOSP SystemUI |
| 应用 ID | `io.github.chorusfruit_233.colorduo` | `io.github.chorusfruit_233.pixelduo` |
| 应用名 | ColorDuo | PixelDuo |
| 适配层 | `ColorOsHooks` | `PixelHooks`（新增） |

共享部分（`TrioRenderer` 绘制器、设置界面 `ui/`、`TrioAppearance`/`TrioGeometry`/`TrioZones`、
`TrioState` 状态机、字体、电量/温度读数）**未改动**。

## PixelOS 适配层做了什么

`app/src/main/java/io/github/yixing233/hyperduo/PixelHooks.java`：

- **入口**：`HyperDuoModule` 在 SystemUI 进程里检测：没有 ColorOS 的
  `com.oplus.systemui.statusbar.pipeline.battery.ui.view.StatBatteryMeterView`，但有
  `PhoneStatusBarView` + `StatusIconContainer` 时，安装 `PixelHooks`。
- **接管**：hook `PhoneStatusBarView.onFinishInflate` / `KeyguardStatusBarView.onFinishInflate`
  拿到 `system_icons` 行；在 `statusIcons`（`StatusIconContainer`）里插入一个绘制三合一体图标的
  `ImageView`，并隐藏原生 Wi-Fi / 移动信号 / 电池视图
  （`wifi_combo`、`mobile_combo`、`battery_meter_composable_view`、ComposeView、`ModernStatusBar*View`）。
  hook `StatusIconContainer.onViewAdded` 跟踪后加入的图标视图；hook `View.setVisibility`
  阻止系统 binder 把已被隐藏的原生图标重新显示。
- **状态来源**（不再依赖 ColorOS 的 view model）：粘性 `ACTION_BATTERY_CHANGED` 广播读电量/充电，
  `WifiManager` 读 Wi-Fi 等级与 Wi-Fi 制式（复用 `WifiStandard`），`TelephonyManager`/`SubscriptionManager`
  读双卡信号；状态写入 `TrioState` 的共享静态量。
- **着色**：hook `ModernStatusBarView.onDarkChanged`（Wi-Fi/移动视图）与
  `StatusBarIconView.onDarkChanged`，把 SystemUI 当前图标颜色写进 `TrioState.ADAPTER_INK`，
  供 `TrioState.foreground()` 使用（未 hook 到时不显示时回退到夜间模式默认色）。
- **刷新**：`TrioHooks.invalidateHosts()` 增加 `PixelHooks` 分支，让 `ClockTicker`、
  `BatteryPresence`、`WifiPresence` 等既有采样器的重绘回调能驱动 Pixel host。
- **更新器**：PixelDuo 的应用 ID 不同，ColorDuo 的 Release APK 无法覆盖安装，
  `UpdateController` 在移植版中禁用在线更新。

## 构建

本机（aarch64 Android proot）构建说明：

- JDK 21、Android SDK Platform `37.0`、Build Tools `37.0.0`（`ANDROID_HOME` 指向 SDK）。
- 官方 Android Build Tools 的 `aapt2` 是 x86_64，无法在 aarch64 上运行；本机用 Termux 的 arm64
  `aapt2` 及依赖库，通过包装脚本让 AGP 调用：

  ```sh
  ./gradlew -Pandroid.aapt2FromMavenOverride=/root/workspace/aapt2-arm64/bin/aapt2 \
      :app:assembleModernDebug :app:assembleLegacyDebug
  ```

- 产物：`app/build/outputs/apk/{modern,legacy}/debug/app-{modern,legacy}-debug.apk`
  （debug 使用仓库内 `.tools/debug.keystore` 开发签名）。

## 安装

1. 在设备的 LSPosed 中启用 **PixelDuo**，作用域勾选 **系统界面（com.android.systemui）**。
2. 重启 SystemUI 或手机。
3. LSPosed 框架需要支持 libxposed API 102（modern），或使用 legacy APK（传统 Xposed API 82）。

> 说明：ColorOS 路径的代码保留未删，模块在 ColorOS 上仍走 `ColorOsHooks`；本移植只在
> PixelOS 上走 `PixelHooks`。

## 仓库

- 代码：<https://github.com/YuanCH-Test/PixelDuo>
- 分支：`pixelduo-port`（默认分支）
- 上游说明保留在 [README-UPSTREAM.md](README-UPSTREAM.md)
