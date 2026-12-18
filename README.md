# Sensor Forward

小米手环 9 三轴加速度采集与标注工具：手环采集 → 手机接收/转发 → PC 上位机录制并标注。

## 组成

| 目录 | 说明 |
| --- | --- |
| `rpk/` | 手环端 Vela QuickApp（加速度采集，经 `interconnect` 发往手机） |
| `android/` | 手机端 Android App（Jetpack Compose，实时波形、CSV 记录、TCP/UDP 转发） |
| `host/` | PC 上位机（Python + CustomTkinter：接收、录制、标注、事件辅助、导出），用法见 `host/README.md` |
| `ml/` | 动作识别模型（PyTorch 因果 TCN 训练/导出/回放），说明见 `ml/README.md` |
| `dist/` | 本地构建产物（不入库，发布包见 GitHub Releases） |

## 下载安装

- 发布包：[GitHub Releases v1.1.0](https://github.com/zeyov/miband-sensorforward/releases/tag/v1.1.0) 中的 `sensor-forward-release.apk`（v1.1.0 / code 6）与 `sensor-forward-release.rpk`（v1.1.0 / code 6）。
- 两个包使用同一签名证书（SHA-256 `B6:3A:35:22:D6:06:BC:4E:C4:E0:D6:BD:1C:CC:2C:60:02:04:E5:AB:ED:6B:90:53:D4:E7:B9:07:6F:BA:33:2D`，CN=Sensor Forward）；安装过旧版的请先卸载。
- 手机端需安装并登录小米运动健康、保持手环连接；上位机启动后会自动检测并申请放行防火墙。

## 使用

1. 手环安装并打开 RPK。
2. 手机安装 APK：实时页查看三轴波形，控制页启停采样/记录 CSV，转发页填写电脑 IP 和端口（默认 9000）后开启转发。
3. PC 运行上位机：

```powershell
cd host
pip install -r requirements.txt
python run.py
```

上位机选定相同协议（UDP/TCP）和端口后点「开始监听」即可实时监控与录制；停止录制后自动进入标注页，支持拖拽框选、标签、事件辅助（录制时按可自定义快捷键打点）及导出标注（CSV/JSON，样本起始索引 `start_index` + 长度 `length`，未标注区间自动补为「其他」）。详见 `host/README.md`。

## 构建

依赖 Node.js、JDK 17+、Android SDK（路径配置在 `android/local.properties`）；`tools/` 中安装 `aiot-toolkit` 与 `create-aiot`。

```powershell
.\build-dist.ps1          # 重建 RPK + APK 并复制到 dist\
```

## 测试

```powershell
python -m unittest discover -s host/tests -v
cd android; .\gradlew.bat :app:testDebugUnitTest
```
