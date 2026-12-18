# Sensor Forward

小米手环 9 三轴加速度采集、转发、录制、标注与实时动作识别工具。

```
手环（Vela QuickApp） → 手机（Android） → Wi-Fi UDP/TCP → PC 上位机（Python）
```

## 功能

- **手环端**：三轴加速度采集，经 `interconnect` 发送到手机。
- **手机端**：实时查看波形、记录 CSV、通过 UDP/TCP 转发到电脑。
- **PC 上位机**：接收数据流、实时波形、录制会话、时间轴标注、事件辅助打点、标注导出（CSV/JSON）、实时动作识别显示。
- **动作识别**：基于因果 TCN 的动作分类模型，当前支持 静止 / 顺时针 / 逆时针 / 响指 / 上下晃动 / 左转手腕 / 右转手腕 七类，未标注区间归入默认状态 静止；类别可由标注数据扩展。25Hz 因果滑窗推理，上位机逐帧显示当前类别与置信度，不保存预测文件。

## 仓库结构

| 目录 | 说明 |
| --- | --- |
| `rpk/` | 手环端 Vela QuickApp |
| `android/` | 手机端 Android App（Jetpack Compose） |
| `gesture-android/` | 手势控制 + 传感转发合并版 Android App（同旧版包名/签名），说明见 [`gesture-android/README.md`](gesture-android/README.md) |
| `host/` | PC 上位机（Python + CustomTkinter），用法见 [`host/README.md`](host/README.md) |
| `ml/` | 动作识别模型训练、导出与回放，说明见 [`ml/README.md`](ml/README.md) |
| `tools/` | 构建辅助脚本与工具 |
| `build-dist.ps1` | 一键构建 RPK 与 APK |

## 下载与运行

- **发布包**：[GitHub Releases](https://github.com/zeyov/miband-sensorforward/releases) 提供 `sensor-forward-release.apk`（Android）与 `sensor-forward-release.rpk`（手环）。APK 与 RPK 使用同一签名证书（CN=Sensor Forward），升级前请卸载旧版本。
- **手势控制 · 传感转发合并版 APK**：[v2.0.0 发布页](https://github.com/zeyov/miband-sensorforward/releases/tag/v2.0.0) 提供 `gesture-release.apk`。它与旧版转发 App、手环 RPK 同包名同签名（`com.sensorforward.bridge`），直接覆盖升级即可：保留旧版实时波形、CSV 录制、UDP/TCP 转发与配置，同时新增手势识别与手机操作；手环 RPK 无需修改。该版本将自绘灵动岛改为澎湃 OS 原生超级岛（`miui.focus.param` 焦点通知 + Android 16 Live Updates），NPU 运行库升级到与 LiteRT 2.5.0 匹配的 QAIRT 2.53.0，并按手环打包节奏逐帧推理修复了手势触发与映射操作。
- **手机端**：安装 APK 并登录小米运动健康、保持手环连接。
- **PC 上位机**（Python 3.12）：

```powershell
python -m venv host\.venv
host\.venv\Scripts\python.exe -m pip install -r host\requirements.txt
host\.venv\Scripts\python.exe host\run.py
```

1. 手环安装并打开 RPK。
2. 手机 App 中查看实时波形、启停采样；在转发页填写电脑的局域网 IP 和端口（默认 `9000`）并开启转发。
3. 上位机选择相同的协议（UDP/TCP）和端口，点击 `监听`。监听后可选择 `录制` 或 `识别`（两者当前互斥）：录制保存会话并进入标注；识别在界面实时显示动作，不保存文件。

更多说明：

- 上位机使用、标注交互、数据格式和防火墙问题排查：[`host/README.md`](host/README.md)
- 动作识别模型结构、训练与评估：[`ml/README.md`](ml/README.md)
- 手势控制 Android App（独立 APK，不改动 RPK）：[`gesture-android/README.md`](gesture-android/README.md)

## 构建

依赖 Node.js、JDK 17+、Android SDK（路径配置在 `android/local.properties`）以及 `tools/` 中的 `aiot-toolkit`、`create-aiot`。

```powershell
.\build-dist.ps1   # 构建 RPK + APK 并输出到 dist\
```

## 测试

```powershell
# 上位机
host\.venv\Scripts\python.exe -m unittest discover -s host/tests -v

# 动作识别模型（需先按 ml/README.md 创建 ml\.venv-xpu）
ml\.venv-xpu\Scripts\python.exe -m unittest discover -s ml/tests -t . -v

# Android
cd android
.\gradlew.bat :app:testDebugUnitTest

# 手势控制 Android App
cd gesture-android
.\gradlew.bat :app:testDebugUnitTest
```
