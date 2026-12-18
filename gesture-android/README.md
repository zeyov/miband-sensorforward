# 手势控制 · 传感转发合并版 Android App（gesture-android）

单个 Jetpack Compose Android 应用，把旧版 Sensor Forward 的**传感波形 / CSV 录制 / UDP·TCP 转发**与**手环手势识别 + 手机操作**合并在一起。**不修改 `rpk/`**，与现有手环端协议完全兼容。

```
手环 RPK（原始加速度流） → 小米互联 SDK（xms-wearable-lib）
    ├─ 25Hz 重采样 + 20 帧窗口 → LiteRT（高通 NPU 优先，CPU 自动回退） → 手势触发 → 手机操作
    └─ 合加速度/三轴波形/运动指标 → CSV 录制（可分享） → UDP/TCP 转发到 PC 上位机
```

## 与现有 RPK / 旧版转发 App 的关系

| 项目 | 值 |
| --- | --- |
| applicationId / 包名 | `com.sensorforward.bridge`（与 RPK 配对要求一致） |
| namespace | `com.sensorforward.gesture` |
| versionName / versionCode | `2.0.0` / `20`（旧版转发 App 为 `1.1.0` / `6`） |
| 签名证书 | 复用 `keystore/sensor-forward.p12`（CN=Sensor Forward，SHA-256 `B6:3A:35:22:…:33:2D`，与 `rpk/sign/*/certificate.pem` 及 `android/keystore` 一致，alias/password 均为 `sensor-forward` / `sensorforward`） |

- 与旧版转发 App 及手环 RPK 同签名，直接覆盖升级即可；旧版的转发配置（`sensor_forward_prefs` 中的主机、端口、UDP/TCP）会保留，手环端 RPK 无需更新，本工程也不改动 `rpk/`。
- 打开 App 会自动拉起前台服务并连接手环，与旧版「打开即连」行为一致；「控制」页的启动按钮只控制是否启用**手势识别**。
- 手势启动时向 RPK 发送 `{"t":"cmd","c":"rate","r":20}`，约 200ms 后发送 `{"t":"cmd","c":"start"}`；停止手势或后台服务时发送 `{"t":"cmd","c":"stop"}`。需要保持手环上的 RPK 在前台运行。
- 旧版 `android/` 转发 App 源码保留不动；旧版功能已完整并入本工程。

## 功能

### 传感转发
- **实时波形**：合加速度、X/Y/Z 三轴数值、三通道独立自动量程波形（单色风格）、运动状态/步数/步频、RMS/峰值、俯仰/横滚、帧数/丢帧/间隔异常、链路状态。
- **采样控制**：开始/停止采样、采样间隔 20 / 60 / 200 ms、PING、清空统计会话、重连（设备信息弹窗内）。
- **CSV 录制**：一键录制/停止，保存到 `Android/data/com.sensorforward.bridge/files/sessions/sensor-*.csv`，停止后可一键分享；格式与旧版一致（`sensor-forward session, protocol v1`）。
- **网络转发**：UDP / TCP 任选，自定义主机与端口，转发 CSV 行流（首包为 `# sensor-forward stream v1.1` 头，TCP 断线自动重试），显示数据包/流量/错误/丢弃统计与错误原因；界面附带 `receiver.py` 命令示例。
- **运行日志**：右上角日志图标打开，可查看与清空。

### 手势控制
- **实时识别**：内置 `assets/model/gesture_model.tflite`（输入 `[1,5,20]`，输出 7 类 logits）及 `gesture_model_config.json`；25Hz 在线线性重采样、20 帧（0.8s）输入窗口、12 帧（0.48s）标签窗口；**每个 25Hz 网格帧都单独推理一次（25 次/秒）**——手环 RPK 每 8 个样本（约 160–200ms）打包发送一次，一包约含 4 个 25Hz 帧，`StreamingWindowEncoder.pushSample` 会为每帧输出一个因果窗口；界面分布环形图使用 EMA（α=0.5）平滑显示。
- **手势类别**：静止 / 顺时针 / 逆时针 / 响指 / 上下晃动 / 左转手腕 / 右转手腕；仅类别标签使用彩色，其余界面黑白。
- **高通 NPU 加速**：LiteRT 2.5.0 `CompiledModel` + `litert-npu-runtime-qualcomm` + QAIRT **2.53.0.261127** 运行库，优先 `Accelerator.NPU` + `QualcommOptions(htpPerformanceMode = HIGH_PERFORMANCE)`；通过 `disableAutoFallbackToCpu()` + `isNonCpuFullyAccelerated()` 校验，NPU 不可用或不支持时自动回退 CPU，并把具体原因写入运行日志。
- **触发判定**：直接使用**原始帧概率**（不走展示用 EMA 平滑），阈值默认 **55%**（设置里 30%–90% 可调）；`420ms` 窗口内累计 `3` 帧同类且置信度达标（「静止」则需连续 3 帧）得到去抖后的稳定标签状态（允许低置信度抖动与 5–6Hz 粗粒度回调，单帧孤峰不误触）。
- **触发方式**（设置页可选）：
  - **边沿触发**（默认）：稳定标签切换到某手势的**那一刻**触发一次，例如 静止 → 响指 触发响指；保持同一手势不重复；回到静止后再次进入或从手势 A 直接切到 B 会再次触发。
  - **状态触发**：只要稳定标签保持在该手势，就按设置的**触发间隔**重复触发该动作（间隔 0.2–5.0s，默认 1.0s，0.1s 步进）；切到其它手势立即触发新手势，回到静止即停止；超级岛仅在进入该手势的那次自动展开。
- **触发反馈**：每次触发都会弹 Toast（`手势 → 动作`）、在控制页显示「上次动作」并写入运行日志；执行失败会给出具体原因（未开无障碍 / 无障碍已开但系统未连接 / 系统版本不支持 / 设备无法执行）。
- **手势映射**：无操作、播放/暂停、下一首、上一首、音量 ±、静音切换、返回、主页、最近任务、通知栏、锁屏（Android 9+）、向上/向下滑动、点击屏幕中心、手电筒开关、截屏（Android 14+）。
- **保活**：`specialUse` 前台服务、Partial WakeLock、`START_STICKY`、开机恢复已启用的手势。转发/录制在服务存活期间后台继续进行。

### 原生小米超级岛（HyperOS 焦点通知）
界面和通知栏里不再自绘「灵动岛」：已删除悬浮窗胶囊（`OverlayCapsule`，不再申请 `SYSTEM_ALERT_WINDOW`）与自定义通知布局（`notification_capsule.xml`），改为按[小米澎湃 OS 官方开发指南](https://dev.mi.com/xiaomihyperos/documentation/detail?pId=2131)在标准通知 `extras` 中附带 `miui.focus.param` / `miui.focus.pics`，由系统 SystemUI 原生渲染：

- **能力检测**：`Settings.System.notification_focus_protocol`（0 无 / 1 OS1 / 2 OS2 / 3 OS3+）、`persist.sys.feature.island`、`content://miui.statusbar.notification.public` 的 `canShowFocus`（应用是否获得焦点通知权限）、通知总开关；Android 16+ 还会检查 `NotificationManager.canPostPromotedNotifications()`。
- **HyperOS 3 超级岛**：手势运行中（待机/识别中）持续更新 `param_v2.param_island`：
  - 小岛 `smallIslandArea.picInfo` 显示应用图标（`miui.focus.pic_app`，192px 正方形 `ic_island.png`）；
  - 大岛 `bigIslandArea.imageTextInfoLeft` 显示「手势控制 · 当前手势/手势待机 · 后置小字（置信度 / NPU·CPU / → 动作）」；
  - 焦点卡片 `baseInfo`、状态栏 `ticker`、息屏 `aodTitle/aodPic` 同步更新；
  - 识别到手势并执行动作时该次更新带 `enableFloat=true`，由系统原生展开超级岛；平时不自动展开；
  - 每 45 秒刷新一次，避免岛超时消失；关闭手势或停止服务时取消该通知并回退为标准通知，岛随即消失。
- **HyperOS 2**：只有 `param_v2` 焦点通知字段（无 `param_island`），显示为焦点通知卡片/状态栏焦点信息。
- **Android 16+ 原生 Live Updates**：同一前台通知额外附带 `EXTRA_REQUEST_PROMOTED_ONGOING` 与 `shortCriticalText`（手势名），在系统允许时以原生状态栏胶囊/Live Update 形式展示；清单中已声明 `POST_PROMOTED_NOTIFICATIONS`。
- **降级**：非澎湃 OS、系统不支持超级岛、未开启焦点通知权限、或 Android 16 未允许实时更新时，只发标准 Android 通知（仍带停止按钮，点击打开 App），不自绘任何假岛。
- **系统授权**：小米对焦点通知/超级岛有平台白名单与用户开关。应用侧会在 `hasFocusPermission` 为真时才附带岛参数；设置页只保留「焦点通知」一项（已就绪显示对勾，未就绪可点击打开系统对应页面：Android 16+ 优先 `ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS`，否则应用通知设置 / 应用详情），在其中允许「焦点通知 / 实时活动」。未获平台白名单时系统会忽略焦点参数并正常显示标准通知。
- **自定义模型**：「模型」页通过系统文件选择器导入 `.tflite`，先做 CPU 校验再写入应用私有目录并热重载（手势识别中不可更换）；可一键恢复内置模型。

### 界面
- 5 个图标化页面（控制 / 转发 / 映射 / 模型 / 设置），黑白色系跟随系统主题（可手动切换），液态玻璃底部 Tab 栏，说明文字精简、权限用图标按钮呈现。控制页权限图标：通知、超级岛（仅系统适用时）、无障碍、电池优化。

## 权限

| 权限 | 用途 |
| --- | --- |
| `POST_NOTIFICATIONS` | Android 13+ 显示前台常驻通知（超级岛/焦点通知依附于该通知） |
| `POST_PROMOTED_NOTIFICATIONS` | Android 16+ 请求 AOSP Live Updates（原生状态栏胶囊）；未授权时系统忽略 |
| 无障碍服务（`GestureAccessibilityService`） | 返回、主页、最近任务、通知栏、锁屏、滑动、点击、截屏等系统操作；不读取屏幕内容 |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | 引导加入电池白名单以减少后台被杀 |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` | 前台常驻服务（手环链路 + 推理 + 转发） |
| `WAKE_LOCK` / `INTERNET` / `RECEIVE_BOOT_COMPLETED` | 保活 / 网络转发 / 重启恢复 |

> `SYSTEM_ALERT_WINDOW`（悬浮窗）已移除，不再使用悬浮窗胶囊。
>
> **无障碍说明**：`GestureAccessibilityService` 在 `onCreate()` 与 `onServiceConnected()` 都会登记实例，并在 `onUnbind()`/`onDestroy()` 清除；系统设置里已开启但 SystemUI 未真正连接时（Android 15/16 进程重启后偶发），控制页会继续显示无障碍图标、日志与 Toast 会提示「无障碍服务已开启但未连接，请到系统设置关闭再重新开启」。识别是否开启优先用 `AccessibilityManager.getEnabledAccessibilityServiceList`（Android 16 可靠），`Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` 仅作兜底。
>
> 非应用商店安装的 APK 在 Android 13+ 上首次开启无障碍时，如系统提示「受限制的设置」，需在应用信息右上角菜单里先允许受限制的设置；HyperOS / MIUI 还需在系统设置中允许「自启动」和「后台运行」以获得最佳保活效果。通知栏的「停止」动作会完整停止前台服务（包括手势、转发、录制）。

## 构建

依赖 JDK 17+、Android SDK 36.1（`local.properties` 中 `sdk.dir`，未提交）。首次需能访问 Google Maven / Maven Central / Gradle 分发站。

```powershell
cd gesture-android
.\gradlew.bat :app:testDebugUnitTest      # 28 个单元测试
.\gradlew.bat :app:assembleRelease        # 输出 app/build/outputs/apk/release/app-release.apk
adb install -r app\build\outputs\apk\release\app-release.apk
```

Release APK 使用仓库内共享签名配置签名（与旧版/RPK 证书一致，可 `apksigner verify --print-certs` 核对 SHA-256 为 `B6:3A:35:22:…:33:2D`）。当前构建产物约 65 MB，主要是 `arm64-v8a` 的高通 QNN 运行库；同时保留 LiteRT AAR 自带的 `armeabi-v7a` / `x86_64` CPU 库。

### 高通 QNN 运行库

`app/src/main/jniLibs/arm64-v8a/` 内置 **QAIRT 2.53.0.261127**（Hexagon v81，对应骁龙 8 Elite Gen 5 / SM8850）裁剪库，与 LiteRT 2.5.0（`litert` / `litert-npu-runtime-qualcomm`，其 `third_party/qairt/workspace.bzl` 固定 QAIRT 2.53.0.261127）版本严格一致，取自 Maven Central `com.qualcomm.qti:qnn-runtime:2.53.0`。APK 安装时与 LiteRT NPU 运行时一起释放，启动 NPU 前由 `GestureEngine` 预加载 `QnnSystem`、`QnnHtp`：

| 文件 | 来源（`qnn-runtime-2.53.0.aar`） |
| --- | --- |
| `libQnnHtp.so`、`libQnnSystem.so`、`libQnnHtpPrepare.so` | `jni/arm64-v8a/` |
| `libQnnHtpV81Stub.so` | `jni/arm64-v8a/` |
| `libQnnHtpV81Skel.so` | `jni/arm64-v8a/`（Hexagon v81 skeleton） |

> 此前仓库内置的是 QAIRT 2.40.0.251030，而 LiteRT 2.5.0 的 Qualcomm dispatch / compiler plugin 按 2.53 头文件构建，运行时 QNN API/backend 版本校验失败（`Qnn library version … is not supported / mismatched`）导致 NPU 始终编译失败并回退 CPU。替换为 2.53.0 后两者匹配；若仍失败，`adb logcat -s GestureEngine` 与 App 运行日志会给出具体原因。

运行时行为可通过 `adb logcat -s GestureEngine` 查看，例如：

```
I GestureEngine: Trying Qualcomm NPU backend
W GestureEngine: NPU unavailable: LiteRtException: ...
I GestureEngine: Using LiteRT CPU backend
```

在非骁龙设备或未包含对应 Hexagon 库的 SoC 上，NPU 编译失败后会自动回退 CPU；界面后端显示 `高通 NPU` 或 `CPU`，服务日志记录 `NPU 不可用，已回退 CPU：<原因>`。其他骁龙型号（如 v79/v75）需要自行把对应版本的 `Skel/Stub` 库加入 `jniLibs/arm64-v8a/`（需与 2.53.0 同版本）。

## 模型转换与自定义模型

内置模型由 `host/data/models/action/model.pt` 转换而来，脚本为：

```powershell
python gesture-android\tools\convert_model.py `
  --torchscript host\data\models\action\model.pt `
  --config host\data\models\action\config.json `
  --out-dir gesture-android\app\src\main\assets\model
```

脚本直接重写网络为 TensorFlow 函数并导出 TFLite，输出与 PyTorch 的最大 logit 误差约 `1.7e-6`，并生成 `gesture_model_config.json`。应用运行时固定读取内置元数据，因此自定义 `.tflite` 必须保持：

- 输入 1 个 float32 张量，形状 `[1, 5, 20]`，通道顺序 `x, y, z, |a|, gap`（channel-major 展平）；
- 输出 1 个 float32 张量，形状 `[1, 7]`（logits），类别顺序与内置一致；
- 算子需被 LiteRT 支持（NPU 不支持时自动走 CPU）。

若修改类别数量或窗口参数，需要同步替换 `gesture_model_config.json` 并重新构建 APK。

## 代码结构

```
gesture-android/
├─ app/src/main/java/com/sensorforward/gesture/
│  ├─ MainActivity.kt / AppPrefs.kt / GestureRepository.kt / AppSigning.kt
│  ├─ band/          WearableBandController.kt（小米互联 SDK 封装）
│  ├─ sensor/        Protocol.kt, SignalProcessor.kt, AutoRange.kt, WaveBuffer.kt,
│  │                 CsvRecorder.kt, NetworkForwarder.kt（旧版转发核心逻辑）
│  ├─ model/         GestureModelConfig.kt, StreamingWindowEncoder.kt, GestureTriggerEngine.kt, GestureEngine.kt
│  ├─ actions/       PhoneAction.kt, PhoneActions.kt, GestureAccessibilityService.kt
│  ├─ service/       GestureControlService.kt（统一前台服务：链路/传感/转发/手势/通知）, BootReceiver.kt
│  ├─ notification/  NotificationHelper.kt（标准通知 + Android 16 Live Updates 请求）,
│  │                 HyperOsIsland.kt（HyperOS 焦点通知/超级岛协议与能力检测）
│  └─ ui/            ControlScreen / ForwardScreen / ForwardWaveform / GestureMapScreen /
│                    ModelScreen / SettingsScreen / Permissions / Components / theme
├─ app/src/main/assets/model/     gesture_model.tflite + gesture_model_config.json
├─ app/src/main/jniLibs/arm64-v8a/ QAIRT 2.53.0.261127 的 QNN v81 运行库
├─ app/src/main/res/drawable-nodpi/ic_island.png（超级岛/焦点通知图标 192×192）
├─ app/src/test/.../             GestureLogicTest.kt + HyperOsIslandTest.kt + SensorCoreTest.kt
├─ tools/convert_model.py
└─ keystore/sensor-forward.p12
```

## 测试与验证

- 单元测试 28 项：手势配置解析、25Hz 重采样/窗口/gap、每帧窗口输出（模拟 RPK 打包发送）、触发状态机（边沿模式进入触发/保持不重复/静止复位/手势直接切换、状态模式按间隔重复/切换立即触发/静止停止、阈值、单帧孤峰不误触、窗口内低置信度抖动容忍、6Hz 粗粒度回调仍可触发、reset 后重新计边沿），HyperOS 岛参数（protocol 1/2/3、param_island 结构、颜色兜底），以及从旧版迁移的协议解析、信号处理、CSV 录制、TCP/UDP 转发、自动量程、无效转发配置拒绝。
- `:app:assembleRelease` 通过 `lintVitalRelease`，`apksigner verify --print-certs` 确认与 RPK 同证书（SHA-256 `B6:3A:…:33:2D`），APK 内包含 LiteRT 2.5.0 + QAIRT 2.53.0 的 arm64-v8a 库，不含自定义通知布局/悬浮窗权限。
- 未在真实 Xiaomi 17 + 手环设备上实测 NPU 编译、HyperOS 超级岛渲染与无障碍动作；真机验证时请保持 RPK 在前台，并查看：控制页/模型页后端是否显示 `NPU`、运行日志是否出现 `模型已加载：高通 NPU 加速`；`adb logcat -s GestureEngine`；超级岛是否在状态栏由系统原生显示（需系统允许本应用焦点通知）；手势触发时的 Toast/「上次动作」/日志。
