# 手势控制 Android App（gesture-android）

独立的 Jetpack Compose Android 应用：直接连接现有手环 RPK，在手机端用 LiteRT 实时识别手势，并按用户配置执行手机操作。**不修改 `rpk/`**，与现有手环端协议完全兼容。

```
手环 RPK（原始 20ms 加速度流） → 小米互联 SDK（xms-wearable-lib） → 25Hz 重采样 + 20 帧窗口
    → LiteRT（高通 NPU 优先，CPU 自动回退） → 稳定触发状态机 → 映射的手机操作
```

## 与现有 RPK / 旧版 App 的关系

| 项目 | 值 |
| --- | --- |
| applicationId / 包名 | `com.sensorforward.bridge`（与 RPK 要求一致） |
| namespace | `com.sensorforward.gesture` |
| versionName / versionCode | `2.0.0` / `20` |
| 签名证书 | 复用 `keystore/sensor-forward.p12`（CN=Sensor Forward，与 `android/keystore` 相同，alias/password 均为 `sensor-forward` / `sensorforward`） |

- 与旧版 Sensor Forward 同包名、同签名，可直接覆盖安装并替换旧 App；手环端 RPK 无需更新。
- 连接链路复用 `app/libs/xms-wearable-lib_1.4_release.aar`，与旧 App 相同的互联授权与节点流程。
- 识别启动时向 RPK 发送 `{"t":"cmd","c":"rate","r":20}`，约 200ms 后发送 `{"t":"cmd","c":"start"}`；退出/停止时发送 `{"t":"cmd","c":"stop"}` 并断开连接。需要保持手环上的 RPK 在前台运行。

## 功能

- **实时识别**：内置 `assets/model/gesture_model.tflite`（输入 `[1,5,20]`，输出 7 类 logits）及 `gesture_model_config.json`；25Hz 在线线性重采样、最近 20 帧（0.8s）输入窗口、标签窗口 12 帧（0.48s），与训练/上位机逻辑一致。
- **手势类别**：静止 / 顺时针 / 逆时针 / 响指 / 上下晃动 / 左转手腕 / 右转手腕；颜色随类别标签显示，其余界面保持黑白配色。
- **高通 NPU 加速**：使用 LiteRT 2.5.0 `CompiledModel` API + `litert-npu-runtime-qualcomm`，优先以 `Accelerator.NPU`、`QualcommOptions(htpPerformanceMode = HIGH_PERFORMANCE)` 编译并推理；通过 `disableAutoFallbackToCpu()` + `isNonCpuFullyAccelerated()` 校验，NPU 不可用或不支持时自动回退到 LiteRT CPU 后端。
- **触发防抖**：连续 3 帧同类且置信度 ≥ 阈值（默认 65%，可在设置中调整）才触发；同一次激活只执行一次，回到「静止」后重新待机；同手势 0.9s 冷却。
- **手势映射**：每个类别可映射到：无操作、播放/暂停、下一首、上一首、音量 ±、静音切换、返回、主页、最近任务、通知栏、锁屏（Android 9+）、向上/向下滑动、点击屏幕中心、手电筒开关、截屏（Android 14+）。
- **保活与胶囊**：
  - 前台服务（`specialUse`）持续运行，自定义常驻通知采用黑色胶囊布局并实时显示状态；
  - 授予「显示在其他应用上层」后，在屏幕顶部居中显示 Dynamic Island 风格黑色悬浮胶囊（待机显示后端，识别时显示彩色圆点、类别、置信度与执行结果）；
  - Partial WakeLock、`START_STICKY`、开机/更新后按上次运行状态自动恢复。
- **界面**：4 个页面（控制 / 映射 / 模型 / 设置），黑白色系并跟随系统浅色/深色（可手动覆盖）；底部为液态玻璃风格悬浮 Tab 栏；手势标签与实时分布环图使用类别色。
- **自定义模型**：在「模型」页通过系统文件选择器导入 `.tflite`，先做 CPU 校验再写入应用私有目录并热重载（运行中需先停止服务）；可一键恢复内置模型。

## 权限

| 权限 | 用途 |
| --- | --- |
| `POST_NOTIFICATIONS` | Android 13+ 显示前台常驻通知胶囊 |
| `SYSTEM_ALERT_WINDOW` | 顶部悬浮胶囊（可选；未授权时使用通知胶囊） |
| 无障碍服务（`GestureAccessibilityService`） | 返回、主页、最近任务、通知栏、锁屏、滑动、点击、截屏等系统操作；不读取屏幕内容 |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | 引导加入电池白名单以减少后台被杀 |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` | 前台常驻服务 |
| `WAKE_LOCK` / `VIBRATE` | 推理保活 / 反馈预留 |
| `RECEIVE_BOOT_COMPLETED` | 重启后恢复运行 |

> HyperOS / MIUI 还需在系统设置中允许「自启动」和「后台运行」以获得最佳保活效果。

## 构建

依赖 JDK 25、Android SDK 36（`local.properties` 中 `sdk.dir`，与 `android/local.properties` 一致，未提交）。首次需能访问 Google Maven / Maven Central / Gradle 分发站。

```powershell
cd gesture-android
.\gradlew.bat :app:testDebugUnitTest      # 5 个单元测试
.\gradlew.bat :app:assembleRelease        # 输出 app/build/outputs/apk/release/app-release.apk
adb install -r app\build\outputs\apk\release\app-release.apk
```

Release APK 直接用仓库内共享签名配置签名（与旧版证书一致）。当前构建产物约 59 MB，主要是 `arm64-v8a` 的高通 QNN 运行库；同时保留 LiteRT AAR 自带的 `armeabi-v7a` / `x86_64` CPU 库。

### 高通 QNN 运行库

`app/src/main/jniLibs/arm64-v8a/` 内置了 QAIRT 2.40.0.251030（Hexagon v81，对应骁龙 8 Elite Gen 5 / SM8850）裁剪库，APK 安装时与 LiteRT NPU 运行时一起释放，启动 NPU 前由 `GestureEngine` 预加载 `QnnSystem`、`QnnHtp`：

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
# 需 torch、tensorflow-cpu、numpy（本仓库用临时 venv 验证）
python gesture-android\tools\convert_model.py `
  --torchscript host\data\models\action\model.pt `
  --config host\data\models\action\config.json `
  --out-dir gesture-android\app\src\main\assets\model
```

脚本直接重写网络为 TensorFlow 函数并导出 TFLite，输出与 PyTorch 的最大 logit 误差约 `1.7e-6`，并生成 `gesture_model_config.json`（类别、颜色、25Hz、20 帧窗口、12 帧标签窗、0.8s/0.48s 等元数据）。应用运行时固定读取内置元数据，因此自定义 `.tflite` 必须保持：

- 输入 1 个 float32 张量，形状 `[1, 5, 20]`，通道顺序 `x, y, z, |a|, gap`（channel-major 展平）；
- 输出 1 个 float32 张量，形状 `[1, 7]`（logits），类别顺序与内置一致；
- 算子需被 LiteRT 支持（NPU 不支持时自动走 CPU）。

若修改类别数量或窗口参数，需要同步替换 `gesture_model_config.json` 并重新构建 APK。

## 代码结构

```
gesture-android/
├─ app/src/main/java/com/sensorforward/gesture/
│  ├─ MainActivity.kt / AppPrefs.kt / GestureRepository.kt
│  ├─ band/          BandProtocol.kt, WearableBandController.kt（小米互联 SDK 封装）
│  ├─ model/         GestureModelConfig.kt, StreamingWindowEncoder.kt, GestureTriggerEngine.kt, GestureEngine.kt
│  ├─ actions/       PhoneAction.kt, PhoneActions.kt, GestureAccessibilityService.kt
│  ├─ service/       GestureControlService.kt, BootReceiver.kt
│  ├─ notification/  NotificationHelper.kt
│  ├─ overlay/       OverlayCapsule.kt
│  └─ ui/            ControlScreen / GestureMapScreen / ModelScreen / SettingsScreen / Components / theme
├─ app/src/main/assets/model/     gesture_model.tflite + gesture_model_config.json
├─ app/src/main/jniLibs/arm64-v8a/ 高通 QNN v81 运行库
├─ app/src/test/.../GestureLogicTest.kt
├─ tools/convert_model.py
└─ keystore/sensor-forward.p12
```

## 测试与验证

- 单元测试覆盖：模型配置解析、25Hz 重采样/通道主序窗口/断流 gap 标记、触发状态机（稳定帧、单次触发、回到静止后重置、冷却、阈值）。
- 在 Android 16 x86_64 模拟器上冒烟验证：安装与启动、前台服务启动、NPU 不可用时回退 CPU、4 个页面与悬浮胶囊渲染、无障碍/悬浮窗权限状态刷新。
- 未在真实 Xiaomi 17 + 手环设备上实测 NPU 编译、手环实流与无障碍动作，属于需要在真机上确认的部分；真机验证时请保持 RPK 在前台并查看 `adb logcat -s GestureEngine` 与页面「后端」状态。
