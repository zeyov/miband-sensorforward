# Sensor Forward · 小米手环 9 三轴加速度采集与转发

手环端（Xiaomi Vela QuickApp `.rpk`）+ 手机端（Android Jetpack Compose `.apk`）配套工程：
手环 9 的三轴加速度计数据 → `system.interconnect` → 小米穿戴 SDK → 手机端实时分析 / CSV 记录 / **TCP·UDP 网络转发**。

## 交付物

| 文件 | 说明 |
| --- | --- |
| `dist/sensor-forward-release.rpk` | 手环端 release 包，`com.sensorforward.bridge` v1.1.0 (code 6) |
| `dist/sensor-forward-release.apk` | 手机端 release 包，`com.sensorforward.bridge` v1.1.0 (code 6)，Jetpack Compose 液态玻璃 UI，v2 签名 |
| `legacy/` | 原始 `sensor-forward-debug.rpk` / `sensor-forward-release.apk` 备份 |

> 发布包：GitHub Releases `v1.1.0` 附带 `sensor-forward-release.apk` 与 `sensor-forward-release.rpk`（与本地 `dist/` 一致；`dist/`、`legacy/` 不入库）。

> **重要：签名已更换。** 原包使用公共测试证书（`CN=wearable`，无对应私钥），本次新生成了一套工程签名密钥，
> RPK 与 APK 都使用它签名（证书 SHA-256 `B6:3A:35:22:D6:06:BC:4E:C4:E0:D6:BD:1C:CC:2C:60:02:04:E5:AB:ED:6B:90:53:D4:E7:B9:07:6F:BA:33:2D`，
> `CN=Sensor Forward`），满足 interconnect 的“同包名 + 同签名”要求。
> 安装时请先卸载手机上/手环上的旧版本，再安装 `dist/` 下的两个新包。
> 密钥：`android/keystore/sensor-forward.p12`（别名/密码 `sensor-forward` / `sensorforward`），
> RPK 签名 PEM：`rpk/sign/debug/`、`rpk/sign/release/`（同一对密钥）。

## 目录结构

```
miband/
├─ dist/                         # 最终交付：sensor-forward-release.rpk / .apk
├─ legacy/                       # 原始旧版包备份
├─ rpk/                          # Vela QuickApp 源码工程（aiot-toolkit 2.0.5）
│  ├─ package.json
│  ├─ src/
│  │  ├─ manifest.json           # features: interconnect/sensor/device/brightness
│  │  ├─ app.ux
│  │  ├─ common/protocol.js      # 协议 v1.1：dt / tt / hello.dev
│  │  ├─ common/bridge.js        # interconnect 封装：队列、超时、载荷模式自适应
│  │  ├─ pages/index/index.ux    # 手环端 UI 与采样逻辑
│  │  ├─ i18n/defaults.json
│  │  └─ common/icon.png
│  ├─ sign/debug|release/        # RPK 签名 private.pem + certificate.pem
│  └─ dist/                      # aiot 输出（com.sensorforward.bridge.release.1.1.0.rpk）
├─ android/                      # Android Gradle 工程（AGP 9.3.1 / Kotlin 2.2.10 / Compose BOM 2026.02.01）
│  ├─ gradlew(.bat), gradle/     # Gradle 9.5.0 wrapper
│  ├─ keystore/sensor-forward.p12
│  └─ app/
│     ├─ build.gradle.kts
│     ├─ libs/xms-wearable-lib_1.4_release.aar   # 小米穿戴 SDK 1.4（官方 demo 仓库提供）
│     └─ src/main/java/com/sensorforward/bridge/
│        ├─ MainActivity.kt
│        ├─ SensorViewModel.kt   # 状态、CSV/转发协调、tick
│        ├─ model/Protocol.kt    # 协议解析（兼容旧帧）
│        ├─ model/SignalProcessor.kt
│        ├─ sensor/WearableController.kt
│        ├─ data/CsvRecorder.kt
│        ├─ net/NetworkForwarder.kt   # TCP/UDP 转发
│        └─ ui/                  # theme/Theme.kt, Glass.kt, WaveformChart.kt, SensorScreen.kt
│     └─ src/test/.../CoreTest.kt     # 9 个单元测试（协议/信号/CSV/TCP/UDP）
├─ host/                         # PC 上位机（Python + CustomTkinter 亮色主题）
│  ├─ run.py                     # 启动入口
│  ├─ requirements.txt
│  ├─ sensor_host/               # protocol / receiver / session / labels / app(UI)
│  ├─ tests/test_core.py         # 10 个核心单元测试
│  └─ README.md                  # 上位机使用说明与文件格式
├─ tools/                        # 本地 npm 工具（aiot-toolkit 2.0.5、create-aiot），不依赖 AIoT-IDE
│  └─ receiver.py                # PC 端 TCP/UDP 裸接收示例脚本
└─ build-dist.ps1                # 一键重建 RPK + APK 并复制到 dist/
```

## 本次修复与改动

### P1 — 时间戳 / 采样率同步（会让数据失真的核心缺陷）

| 位置 | 修复 |
| --- | --- |
| 手环 `protocol.js` | 帧新增 `dt`（当前档位间隔 ms）；`ts` 改为**帧内首样本的手环 `Date.now()`**，不再用 flush 时刻；新增 `tt` 数组记录每个样本相对 `ts` 的**真实回调时间偏移** |
| 手环 `bridge.js` | `pushBatch(batch, dt)` 将当前档位传入 `buildFrame` |
| 手环 `index.ux` | 采样回调里为每个样本记录 `Date.now()`；切换档位前先用旧间隔 flush，再改 `intervalMs`，随后发送 `evt rate` |
| 手机 `SensorViewModel` | 优先用 `ts + tt[i]` 作为每个样本时间戳；旧帧（无 `tt`/`dt`）回退到旧算法保持兼容 |
| 手机 事件处理 | `hello` / `evt`（start/stop/rate）/ `pong` 里的 `interval` 都会同步 `lastIntervalMs` 与 `SignalProcessor.nominalDt`，同时更新帧 `dt` |

### P2

- **`hello` 设备信息为空**：手环 `readDeviceInfo()` 拿到 `brand/model/osVersion/platformVersion/deviceType` 后通过 `bridge.setDeviceInfo()` 写入，`onopen` 的 `hello.dev` 携带真实设备信息；手机日志显示设备型号并解析保存。
- **队列丢帧与序号缺口**：手环队列上限调整为 12 帧、丢弃计入 `dropped` 诊断；手机端检测 `seq` 连续缺口，累计 `lostFrames`、写日志，并在“数据链路”卡片显示“丢帧 N”。
- **`dbg` 日志噪声**：手机端 `TYPE_DBG` 静默忽略，不再每 5 秒打印“未知类型 dbg”。

### P3

- 多节点时通过 `isWearAppInstalled` 优先选择装有本应用的节点，而非盲取 `list[0]`。
- 两端版本保持 `1.1.0` / `versionCode 6` 不随修复递增；RPK 未改动功能时保持原包不动，APK 继续使用与 RPK 相同的签名证书。
- 网络转发：TCP 连接超时改为 4 秒；连接失败时把 `SocketTimeoutException` / `ConnectException` / `NoRouteToHostException` 映射为中文排查提示（防火墙/上位机未监听/IP 错误）；转发页增加排障提示。
- `getApkStatus()` 保留存在性判断；`SystemViewModel` 重连/销毁清理 listener、recorder、forwarder。
- 手环端 `onopen/onclose/onerror/onmessage` 增加 `disposed` 保护；`system.battery`（未使用）从 features 移除。
- 手环端保持 `setKeepScreenOn`，手机端 `FLAG_KEEP_SCREEN_ON`。
- **手环 UI 按官方多屏规范重写**（参考 `guide/design/multi-screens`、`guide/multi-screens/specs` 与官方代码示例）：
  - 手环 9 为 192×490 胶囊屏（DPR 2.0，designWidth 192，px 随基准宽度等比缩放）；根布局 `100% × 100%` 弹性列布局，`.card` 用 `flex: 1` 吃掉剩余高度，所有横向区域用 `%` / `flex: 1`，不再用固定宽度相加（规避 px 换算 ±1px 的错行/溢出）。
  - 主按钮改用官方表单组件 `<input type="button">`（之前的 `<text>` 被当作纯文本，盒高度不生效导致控件重叠）；三档速率芯片改为 `div` 容器 + 内部 `text` 居中，点击区域即盒子本身。
  - 按官方安全区图示为胶囊屏留出顶部 50px / 底部 28px / 两侧 12px 内边距；`@media screen and (aspect-ratio >= 1/2)` 提供矮屏/矩形屏紧凑样式，`@media screen and (shape: circle)` 为圆屏增加两侧留白。
  - 主页面与诊断页用 `if` 条件渲染切换（隐藏页不占布局）；诊断页列表放入 `scroll`（`flex: 1`），9 项参数与底部两个 `input` 按钮在任何屏高下都不重叠；提示文本用 `lines` + `text-overflow: ellipsis` 限制行数。

### 新增：网络转发（TCP / UDP）

- 手机端“网络转发”卡片：目标主机、端口、UDP/TCP 切换、开始/停止（配置持久化到 SharedPreferences）。
- 转发内容与 CSV 文件完全一致的行格式；开启后**每收到一帧样本就作为一个 chunk 发送**（与是否记录 CSV 相互独立，也可同时开启）：
  - 连接/启动后首包为注释头：
    `# sensor-forward stream v1.1, format=csv, fields=device_time_ms,seq,x_g,y_g,z_g,|a|_g,lin_x,lin_y,lin_z,steps,activity\n`
  - 之后每帧 chunk 为若干行：`device_time_ms,seq,x_g,y_g,z_g,|a|_g,lin_x,lin_y,lin_z,steps,activity\n`
  - **TCP**：长连接，断线每 ~1.5s 自动重连；断线期间计 `dropped`。
  - **UDP**：每个帧 chunk 一个 DatagramPacket（首包为头部，单包上限 60000 字节自动分片）；无连接；解析失败/发送失败会重试解析主机并计入 `errors`。
- 所有 socket I/O 在单独后台线程的 256 长度有界队列中执行，不阻塞 UI；界面实时显示数据包/流量/错误/丢弃/当前状态。
- PC 端接收示例：`python tools/receiver.py --mode udp --port 9000 --out session.csv`（或 `--mode tcp`，`--bind 0.0.0.0`）。
- APK 新增 `INTERNET` 权限。

### 新增/重写：Jetpack Compose 液态玻璃界面

- 深色渐变 + 缓慢漂移的彩色光晕背景（约 15 fps 更新，避免全屏径向渐变 60 fps 重绘）；半透明玻璃卡片（渐变高光、渐变描边、投影）、玻璃按钮/胶囊/Tab、玻璃输入框。
- 顶部常驻 Header（标题 + 连接状态胶囊 + 节点/设备副标题），下方用悬浮液态玻璃 **底部 Tab 栏** 分成 4 个独立页面（左右滑动过渡动画，各页保留自己的滚动位置）：
  - **实时**：合加速度主卡片（环形仪表 + X/Y/Z 三轴块 + Hz/样本/载荷）、**三通道独立分行波形**（X/Y/Z 各占一行，每行显示轴名、实时值、当前量程，量程按该轴可见窗口峰值自动缩放：峰值×1.15 留余量、下限 0.25 g、按 0.05 g 取整、320ms 平滑过渡，不裁剪不固定量程）、运动指标（活动状态/步数/步频/RMS/峰值/俯仰/横滚/帧数/丢帧/间隔异常，链路超时提示）。
  - **控制**：连接与设备信息卡（状态/节点/手环应用/设备/系统/采样间隔/载荷/帧样本/丢帧/链路 + 重新连接按钮）和手表控制卡（开始/停止采样、采样间隔 20/60/200ms、记录 CSV、PING、清空、最近文件 + 分享 CSV）。
  - **转发**：UDP/TCP 选择、目标主机/端口、开始/停止网络转发、实时数据包/流量/错误/丢弃统计 + 流格式与接收端命令示例。
  - **日志**：全屏运行日志列表（LazyColumn，自动滚到最新，支持清空日志）。
- 保留原有的 `WearableController` 连接逻辑（获取节点 → 检查/申请 `DEVICE_MANAGER` 权限 → 注册消息监听 → 重试）。

## PC 上位机（host/）

`python host/run.py`（亮色 CustomTkinter 界面）：监听手机转发流（UDP/TCP 9000）→ 实时三轴波形（独立自动量程）→ 录制时间戳+三轴原始数据到 `host/data/sessions/session_*/raw.csv` 与 `meta.json` →「数据标注」页直接拖拽框选/拖动边界、点标签添加标注（录制时按可自定义快捷键/组合键记录的事件会显示在时间轴上辅助对齐），自动保存并导出含样本起始索引与长度（start_index/length）的 CSV/JSON 标注结果。支持直接打开手机导出的 `sensor-*.csv` 进行离线标注。详细说明见 `host/README.md`。

## 协议 v1.1 摘要

手环 → 手机：

```json
{"t":"hello","v":1,"ts":0,"interval":60,"dev":{"brand":"Xiaomi","model":"...","osVersion":"...","platformVersion":"...","deviceType":"watch"}}
{"t":"a","s":12,"ts":1700000000000,"dt":60,"u":1000,"d":[[12,-3,998],[10,-4,997]],"tt":[0,61]}
{"t":"evt","v":1,"ts":0,"e":"rate","interval":20}
{"t":"pong","v":1,"ts":0,"interval":60,"samples":123,"sent":10,"failed":0}
{"t":"dbg", "...": "..."}
```

- `ts`：帧内首样本手环时间（epoch ms）；`dt`：标称采样间隔 ms；`tt[i]`：第 i 个样本相对 `ts` 的实际回调时刻偏移 ms；`u`：定点缩放（1000 → 毫 g）。
- 手机 → 手环：`{"t":"cmd","c":"start|stop|ping|rate","r":20}`。

## 构建（不安装 AIoT-IDE）

依赖：Node.js（本机 v24）、JDK（本机 `C:\Program Files\Java\jdk-25.0.3`）、Android SDK（`C:\Data\android_sdk`，`local.properties` 已配置）。`tools/` 下已安装 `aiot-toolkit@2.0.5` 与 `create-aiot@2.0.5`。

```powershell
# 一键重建并复制到 dist/
.\build-dist.ps1

# 或分别构建
cd rpk
..\tools\node_modules\.bin\aiot.cmd release        # → rpk\dist\com.sensorforward.bridge.release.1.1.0.rpk
cd ..\android
.\gradlew.bat :app:testDebugUnitTest :app:assembleRelease   # → app\build\outputs\apk\release\app-release.apk
```

## 已验证

- RPK：aiot-toolkit 2.0.5 `release` 构建成功；产物证书与 APK 签名证书一致；编译产物确认包含 `dt` / `tt` / `setDeviceInfo` / `disposed` 保护。
- APK：release 构建成功；`apksigner verify` 通过（v2 签名，1 个签名者）；9 个 JVM 单元测试全部通过（协议新旧帧解析 / hello 包裹与设备字段 / evt interval / dbg / SignalProcessor / CSV / TCP 回环 / UDP 回环 / 非法配置）。
- UI：Android 16 模拟器（1080×2400）安装启动、滚动、UDP 转发开关交互及截图检查通过，无崩溃日志；模拟器无小米运动健康，因此手环链路需真机验证。

## 真机使用步骤（手环 9）

1. 卸载手机上旧版 App、手环上旧版快应用（签名已更换）。
2. 安装 `dist/sensor-forward-release.apk`；确保已安装并登录小米运动健康、手环 9 已连接蓝牙。
3. 用你的常规方式安装 `dist/sensor-forward-release.rpk` 到手环（如 `aiot` 工具链 / 原安装通道），打开“传感器中继”。
4. 打开手机 App → 自动搜索节点并申请“设备管理/数据管理”权限（同意）→ 状态变为“监听中”。
5. 手机点“开始采样”，手环页面开始采样并保持常亮；手机显示约 16.7 Hz（60ms 档）/50 Hz（20ms 档）/5 Hz（200ms 档，可能受手环固件回调频率限制）。
6. 切换手环或手机上的 20/60/200ms 档位，确认手机基准间隔与 Hz 随档位正确变化（P1 验证点）。
7. 需要网络转发时：填写 PC 的局域网 IP 与端口，选择 UDP/TCP，点“开始网络转发”；PC 运行：
   ```powershell
   python tools\receiver.py --mode udp --bind 0.0.0.0 --port 9000 --out session.csv
   # 或 --mode tcp
   ```
   注意放行 Windows 防火墙对应 UDP/TCP 端口。
8. 记录 CSV 保存在 `Android/data/com.sensorforward.bridge/files/sessions/sensor-YYYYMMDD-HHmmss.csv`，可在 App 内点“分享 CSV”，或 `adb pull` 获取。

## 局域网转发连接不上排查（TCP 超时 / 收不到数据）

Android 端只声明了 `INTERNET` 权限（已校验 APK manifest）；Android 16 的本地网络保护目前是应用自愿开启（opt-in），本应用 `targetSdk 36`，不涉及额外权限问题。若手机“网络转发”一直超时或上位机收不到数据，按顺序排查：

1. **Windows 防火墙（最常见，上位机已自动处理）**：Windows 入站策略为“阻止”，如果当前 Wi-Fi 是“专用网络”而 Python 的放行规则只存在于“公用网络”，手机发来的 TCP SYN 会被静默丢弃，手机就会报 `SocketTimeoutException` 连接超时。上位机启动后会自动检测 9000 端口的 TCP/UDP 入站规则，并在缺失时弹出一次 UAC 管理员授权，点「是」自动添加（侧栏“防火墙”显示“已放行 TCP/UDP 9000”）；如果取消了授权或改了端口，点侧栏「放行防火墙」或在开始监听时自动重新申请。也可手动以管理员运行 `host\allow_firewall.ps1`。
2. **目标 IP 填错网卡**：电脑可能同时有 VPN/代理（FlClash、Tailscale）、VMware 等虚拟网卡，不能填 `11.x`、`100.x`、`192.168.252.1` 这类地址；上位机左侧“数据接收”会自动显示本机 WLAN 局域网 IP（例如 `192.168.101.188（WLAN）`），手机“目标主机”填这个。
3. **同一局域网**：手机和电脑连同一个 Wi-Fi（非访客网络），关闭路由器“AP 隔离/客户端隔离”；暂时关闭手机移动数据或 VPN，避免流量不走局域网。
4. **上位机状态**：必须先在左侧点击“开始监听”，状态胶囊显示“UDP 监听中/TCP 等待连接”；TCP 下手机连上后上位机显示“TCP 接收中”和客户端地址。
5. 如果仍超时：暂时退出电脑上的 VPN/代理 TUN 软件（如 FlClash）再试。
