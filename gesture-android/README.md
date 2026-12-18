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
| 签名证书 | 复用 `keystore/sensor-forward.p12`（CN=Sensor Forward，与 `android/keystore` 相同，alias/password 均为 `sensor-forward` / `sensorforward`） |

- 与旧版转发 App 同包名、同签名，直接覆盖升级即可；旧版的转发配置（`sensor_forward_prefs` 中的主机、端口、UDP/TCP）会保留，手环端 RPK 无需更新。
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
- **实时识别**：内置 `assets/model/gesture_model.tflite`（输入 `[1,5,20]`，输出 7 类 logits）及 `gesture_model_config.json`；25Hz 在线线性重采样、20 帧（0.8s）输入窗口、12 帧（0.48s）标签窗口。
- **手势类别**：静止 / 顺时针 / 逆时针 / 响指 / 上下晃动 / 左转手腕 / 右转手腕；仅类别标签使用彩色，其余界面黑白。
- **高通 NPU 加速**：LiteRT 2.5.0 `CompiledModel` + `litert-npu-runtime-qualcomm`，优先 `Accelerator.NPU` + `QualcommOptions(htpPerformanceMode = HIGH_PERFORMANCE)`；通过 `disableAutoFallbackToCpu()` + `isNonCpuFullyAccelerated()` 校验，NPU 不可用或不支持时自动回退 CPU。
- **触发防抖**：连续 3 帧同类且置信度 ≥ 阈值（默认 65%，可在设置中调整）；同一次激活只触发一次，回到「静止」后重置；同手势 0.9s 冷却。
- **手势映射**：无操作、播放/暂停、下一首、上一首、音量 ±、静音切换、返回、主页、最近任务、通知栏、锁屏（Android 9+）、向上/向下滑动、点击屏幕中心、手电筒开关、截屏（Android 14+）。
- **保活与悬浮胶囊**：`specialUse` 前台服务（黑色胶囊通知）、可选顶部黑色悬浮胶囊、Partial WakeLock、`START_STICKY`、开机恢复已启用的手势。转发/录制在服务存活期间后台继续进行。
- **自定义模型**：「模型」页通过系统文件选择器导入 `.tflite`，先做 CPU 校验再写入应用私有目录并热重载（手势识别中不可更换）；可一键恢复内置模型。
- **界面**：5 个图标化页面（控制 / 转发 / 映射 / 模型 / 设置），黑白色系跟随系统主题（可手动切换），液态玻璃底部 Tab 栏，说明文字精简、权限用图标按钮呈现。

## 权限

| 权限 | 用途 |
| --- | --- |
| `POST_NOTIFICATIONS` | Android 13+ 显示前台常驻通知 |
| `SYSTEM_ALERT_WINDOW` | 顶部悬浮胶囊（可选；仅手势运行时显示） |
| 无障碍服务（`GestureAccessibilityService`） | 返回、主页、最近任务、通知栏、锁屏、滑动、点击、截屏等系统操作；不读取屏幕内容 |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | 引导加入电池白名单以减少后台被杀 |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` | 前台常驻服务（手环链路 + 推理 + 转发） |
| `WAKE_LOCK` / `INTERNET` / `RECEIVE_BOOT_COMPLETED` | 保活 / 网络转发 / 重启恢复 |

> HyperOS / MIUI 还需在系统设置中允许「自启动」和「后台运行」以获得最佳保活效果。通知栏的「停止」动作会完整停止前台服务（包括手势、转发、录制）。

## 构建

依赖 JDK 25、Android SDK 36（`local.properties` 中 `sdk.dir`，未提交）。首次需能访问 Google Maven / Maven Central / Gradle 分发站。

```powershell
cd gesture-android
.\gradlew.bat :app:testDebugUnitTest      # 14 个单元测试
.\gradlew.bat :app:assembleRelease        # 输出 app/build/outputs/apk/release/app-release.apk
adb install -r app\build\outputs\apk\release\app-release.apk
```

Release APK 使用仓库内共享签名配置签名（与旧版/ RPK 证书一致）。当前构建产物约 59 MB，主要是 `arm64-v8a` 的高通 QNN 运行库；同时保留 LiteRT AAR 自带的 `armeabi-v7a` / `x86_64` CPU 库。

### 高通 QNN 运行库

`app/src/main/jniLibs/arm64-v8a/` 内置 QAIRT 2.40.0.251030（Hexagon v81，对应骁龙 8 Elite Gen 5 / SM8850）裁剪库，APK 安装时与 LiteRT NPU 运行时一起释放，启动 NPU 前由 `GestureEngine` 预加载 `QnnSystem`、`QnnHtp`：

| 文件 | 来源 |
| --- | --- |
| `libQnnHtp.so`、`libQnnSystem.so`、`libQnnHtpPrepare.so` | `qairt/.../lib/aarch64-android/` |
| `libQnnHtpV81Stub.so` | `qairt/.../lib/aarch64-android/` |
| `libQnnHtpV81Skel.so` | `qairt/.../lib/hexagon-v81/unsigned/` |

运行时行为可通过 `adb logcat -s GestureEngine` 查看，例如：

```
I GestureEngine: Trying Qualcomm NPU backend
W GestureEngine: NPU unavailable: LiteRtException: Failed to compile model
I GestureEngine: Using LiteRT CPU backend
```

在非骁龙设备或未包含对应 Hexagon 库的 SoC 上，NPU 编译失败后会自动回退 CPU；界面后端显示 `高通 NPU` 或 `CPU`。其他骁龙型号（如 v79/v75）需要自行把对应 Skel/Stub 库加入 `jniLibs/arm64-v8a/`。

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
│  ├─ service/       GestureControlService.kt（统一前台服务：链路/传感/转发/手势）, BootReceiver.kt
│  ├─ notification/  NotificationHelper.kt
│  ├─ overlay/       OverlayCapsule.kt
│  └─ ui/            ControlScreen / ForwardScreen / ForwardWaveform / GestureMapScreen /
│                    ModelScreen / SettingsScreen / Components / theme
├─ app/src/main/assets/model/     gesture_model.tflite + gesture_model_config.json
├─ app/src/main/jniLibs/arm64-v8a/ 高通 QNN v81 运行库
├─ app/src/test/.../             GestureLogicTest.kt + SensorCoreTest.kt
├─ tools/convert_model.py
└─ keystore/sensor-forward.p12
```

## 测试与验证

- 单元测试 14 项：手势配置解析、25Hz 重采样/窗口/gap、触发状态机（稳定帧、单次触发、重置、冷却、阈值），以及从旧版迁移的协议解析、信号处理（步数/间隔）、CSV 录制、TCP/UDP 转发、自动量程、无效转发配置拒绝。
- Android 16 x86_64 模拟器冒烟验证：覆盖升级安装、启动自动连接前台服务、CPU 回退、5 个页面与 5 项 Tab 栏渲染、CSV 录制文件创建与分享按钮出现、UDP 转发启动并进入已连接状态、手势启动/停止状态切换。
- 未在真实 Xiaomi 17 + 手环设备上实测 NPU 编译、手环实流与无障碍动作；真机验证时请保持 RPK 在前台并查看 `adb logcat -s GestureEngine`、转发页波形/统计与页面「后端」状态。
