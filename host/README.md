# Sensor Forward 上位机（PC 端采集与数据标注软件）

配合手机端 `sensor-forward-release.apk` 的「网络转发」功能使用：接收手机经 Wi-Fi 发来的三轴加速度 CSV 流，实时显示波形，录制「时间戳 + 三轴原始数据」，离线/实时可视化，并在时间轴上框选区间打标签、导出标注结果。GUI 使用 **CustomTkinter**（亮色主题），图表使用 Matplotlib。

## 目录结构

```
host/
├─ run.py                     # 启动入口（支持 --data-dir / --smoke / --no-firewall）
├─ allow_firewall.ps1         # 防火墙放行脚本（手动兜底；默认由 App 自动申请 UAC 放行）
├─ requirements.txt           # customtkinter, matplotlib, numpy, torch (CPU)
├─ README.md
├─ sensor_host/
│  ├─ __init__.py
│  ├─ config.py               # 亮色主题调色板、路径、默认值、标签颜色
│  ├─ protocol.py             # 手机 CSV 流的增量解析（Sample / StreamParser / 丢帧统计）
│  ├─ receiver.py             # 后台 UDP / TCP 监听线程，原始字节入队
│  ├─ settings.py             # 持久化设置（事件快捷键）与按键组合格式化
│  ├─ icons.py                # 程序绘制的按钮图标（PIL）
│  ├─ action.py               # 动作识别运行时：TorchScript 折模型集成、25Hz 流式重采样、推理线程
│  ├─ session.py              # raw.csv + meta.json 录制、会话加载、标注 CSV/JSON 读写
│  ├─ labels.py               # 标签及颜色持久化（data/labels.json）
│  ├─ network_info.py         # 自动检测本机 WLAN 局域网 IP
│  ├─ firewall.py             # 自动检测并申请 UAC 添加 Windows 防火墙入站规则
│  └─ app.py                  # CustomTkinter 主界面（实时监控 / 数据标注）
├─ tests/
│  ├─ test_core.py            # 核心单元测试（协议/录制/标注/事件/索引/收发）
│  ├─ test_firewall.py        # 防火墙规则逻辑测试
│  ├─ test_settings.py        # 事件快捷键组合与持久化测试
│  └─ test_action.py          # 动作识别流式重采样/模型加载/推理线程测试
└─ data/
   ├─ models/action/          # 训练好的动作识别模型产物（已入库）
   │  ├─ config.json          # 类别、颜色、窗口/采样参数、每折留出会话、归一化统计量
   │  ├─ fold_0.pt … fold_5.pt  # 6 个折模型（TorchScript，CPU 推理）
   │  └─ metrics.json / metrics.md  # 训练评估结果
   ├─ labels.json             # 标签列表及颜色（运行时生成）
   ├─ settings.json           # 应用设置（如事件快捷键，默认 E，运行时生成）
   └─ sessions/               # 录制/标注数据（本地保留，不入库）
      └─ session_YYYYMMDD-HHMMSS/
         ├─ raw.csv           # 时间戳 + 三轴原始数据（录制结果）
         ├─ meta.json         # 会话元数据（模式、样本数、时长、估算频率、丢帧、事件数等）
         ├─ events.csv        # 录制时按事件快捷键记录的时间标记（辅助标注，不参与导出）
         └─ annotations.csv   # 该会话的标注（自动保存，含样本索引与长度）
```

## 安装与启动

上位机使用独立虚拟环境 `host/.venv`（与训练用的 `ml/.venv-xpu` 分开；上位机只用 CPU 推理）：

```powershell
cd C:\Data\Code\miband
python -m venv host\.venv
host\.venv\Scripts\python.exe -m pip install -r host\requirements.txt
host\.venv\Scripts\python.exe host\run.py
# 可选：host\.venv\Scripts\python.exe host\run.py --data-dir D:\my_sessions
```

依赖：Python 3.12（推荐，当前环境为 3.12.10）、customtkinter 6.0.0、matplotlib、numpy、torch 2.7.1+cpu。`--data-dir` 只覆盖录制/标注数据目录，动作识别模型仍从 `host\data\models\action\` 加载。

## 界面与使用流程

界面结构（亮色主题）：

- **右上角**：三个状态图标（监听 / 录制 / 识别），悬停显示名称与开启/关闭状态；灰色=关闭，蓝/红/紫=开启。页面内不显示大标题（仅保留系统窗口标题）。
- **左侧栏**：
  - `接收`：UDP/TCP、监听地址/端口、`监听` 按钮；下方显示本机 IP 和防火墙状态（盾牌图标可手动放行）。
  - `录制 / 识别`：两个并列的模式按钮；`自动加载`、事件快捷键按钮（旗帜 + 当前快捷键，如 `E`）、改键按钮（键盘图标）在下方一排。
  - `会话`：会话列表、刷新/加载/删除三个图标按钮、`打开 CSV`。
- **右侧「实时监控」**：顶部显示当前动作与四类概率条；中间一行显示 |a|、X/Y/Z、速率、样本数；下方 X/Y/Z 三轴波形（最近 12 秒，按可见窗口峰值自动缩放，下限 0.25 g）。
- **右侧「数据标注」**：标注工具与波形交互（见下文）。

1. **手机端**：在「转发」Tab 选择 UDP 或 TCP，目标主机填电脑的局域网 IP，端口默认 9000，点「开始网络转发」；手环开始采样后手机即持续发送。
2. **上位机监听**：左侧「接收」选择相同协议（UDP/TCP）与端口，点 `监听`。Windows 防火墙需放行对应 UDP/TCP 入站端口。底部右侧状态栏显示 `模式 地址 · 样本数 · 实时频率`；左侧显示本机 IP 和防火墙状态（检测/等待授权/已放行）。
   - 开始监听**不会**自动开启录制或动作识别，两者都保持关闭。
3. **实时监控** Tab：顶部动作识别卡显示当前动作、置信度和四类概率；下方指标条显示 |a|、X/Y/Z、速率、样本数；再下方是 X/Y/Z 波形。
4. **录制 / 识别（监听的两个并列下游模式，目前互斥）**：
   - 未监听时两个按钮都禁用；开始监听后 `录制` 和 `识别` 都可用（绿色/紫色按钮），但**不能同时开启**。
   - **录制**：点 `录制` 后按钮变为红色 `停止录制`，`识别` 按钮变灰禁用（提示“录制中不可用”）；数据写入 `data/sessions/session_*/raw.csv`，录制中按事件快捷键（默认 **`E` 键**，可点键盘图标改键，支持 `F2`、`Ctrl+E`、`Ctrl+Shift+E`、`Alt+1` 等，`Esc` 取消，保存在 `data/settings.json`）或点旗帜事件按钮打事件标记，追加写入 `events.csv`；点 `停止录制` 后生成 `meta.json`，默认自动加载到「数据标注」页。录制期间 `自动加载`、事件按钮、改键按钮可用；识别中这些选项禁用。
   - **识别**：监听中且未录制时点 `识别`，按钮变为红色 `停止识别`，`录制` 按钮与录制选项禁用（提示“识别中不可用”）；顶部动作识别卡开始逐帧显示当前类别（静止 / 其他 / 顺时针 / 逆时针）、置信度和四类概率条。刚开启时需累积 0.8 秒数据（显示 `…`），之后约 25Hz 更新（概率做轻量平滑）。**识别只显示，不保存任何预测文件**，也不写入会话目录。
   - 停止监听时，正在运行的录制或识别会自动停止并恢复初始状态。模型缺失/加载失败时 `识别` 按钮保持禁用，悬停提示“模型未加载”；录制和原有标注功能不受影响。
5. **数据标注** Tab（直接操作波形）：
   - **拖拽框选**：在任意波形上按住左键拖拽即可画出时间选区；已有标注区域受保护——新拖拽选区不会覆盖已标注区间，拖过标注时自动截断在标注边界（留 1ms 保护带避免共用边界样本），从标注内部向外拖拽只选中旁边的空白区间；拖动选区**边缘**调整起止、拖动选区**内部**整体平移时同样不能越过相邻已有标注；选区边界显示方形手柄，鼠标靠近边缘/内部会变成对应光标；
   - **快速标注**：点击标签胶囊或按数字键 `1–9` 选标签（`+` 图标新增颜色标签），按 `Enter` 或点「添加标注」提交；接着拖拽新区间即可继续下一条；
   - **编辑已有标注**：单击图上某条标注即可选中（显示手柄并同步到表格/输入框/备注）；拖动边界或内部直接修改区间，点击其它标签胶囊直接改标签，按 `Enter` 或「更新标注」提交备注/数值；双击表格行可放大到该标注；
   - **删除与撤销**：`Delete/BackSpace` 或工具栏垃圾桶图标删除选中标注（无弹窗，可连续删除）；清空图标删除全部标注；`Ctrl+Z` 撤销最近一次增删改；
   - **缩放平移**：鼠标滚轮以光标为中心缩放时间轴，右键按住拖动平移，`0` 或四角全览图标恢复全范围；缩放后波形自动按可见窗口重采样并自动量程；
   - **事件辅助**：录制时记录的事件在图上显示为橙色虚线和 `E1/E2…` 标记，鼠标悬停会显示事件序号与时间；拖拽选区边界靠近事件时自动吸附到事件时间；事件只作参考，不写入标注文件也不影响导出。
   - `Esc` 清除当前选区；起/终数值框保留用于精确微调；所有修改自动保存到会话目录 `annotations.csv`，「导出标注」可另存 CSV（UTF-8-SIG）或 JSON。
6. **会话管理 / 打开 CSV**：左侧「会话」列表双击或点文件夹图标加载选中会话；刷新图标刷新列表；**垃圾桶图标（或列表选中后按 `Delete`）删除选中会话**（弹窗确认，删除整个会话目录 `raw.csv / meta.json / events.csv / annotations.csv`，正在查看的会话被删后自动清空标注页，正在录制的会话不可删）。`打开 CSV` 支持直接打开手机端导出的 `sensor-*.csv`（自动忽略多余列，标注保存为同目录 `<文件名>_annotations.csv`）。
7. 界面按钮尽量使用图标（监听、录制、识别、事件、改键、防火墙、刷新/加载/删除、全览/撤销/删除/清空/导出、新增标签等），鼠标悬停图标或禁用按钮会显示简短提示与快捷键。

## 动作识别说明

- 实时推理在独立后台线程运行（`sensor_host/action.py`），CPU 推理即可满足 25Hz；输入按训练时相同规则在线重采样为 25Hz（40ms/帧）并切 0.8s 因果窗，前 0.8s 显示 `…`。
- 模型从 `host/data/models/action/config.json` 读取类别和参数，并加载其中列出的全部折模型（当前 6 个 `fold_*.pt`），对概率取平均；归一化统计量已嵌入每个 TorchScript 模型。
- 界面仅显示当前类别、置信度和四类概率条；**不生成任何预测文件，不改变 raw.csv / annotations.csv / events.csv**。
- 识别与录制目前互斥，停止监听会自动停止识别；开始监听不会自动开启识别。

## 局域网连不上 / 手机报 Socket 超时

1. 左侧“接收”会自动检测并显示本机 WLAN 局域网 IP（例如 `192.168.101.188（WLAN）`）；手机“目标主机”必须填它，不要填 VPN（FlClash/Tailscale）、VMware 等虚拟网卡地址。手机与电脑需连同一 Wi-Fi 且路由器未开 AP 隔离。
2. **Windows 防火墙（应用自动处理）**：默认入站策略是阻止；手机 TCP 连接会被丢包直到超时（`SocketTimeoutException`）。上位机启动后会自动检测当前端口的 TCP/UDP 入站规则（Private/Domain 放行），缺失时自动弹出一次 **UAC 管理员授权**，点「是」即自动添加规则；侧栏“防火墙”状态会显示检测/等待授权/已放行/已关闭。取消授权或之后换了端口时，可点侧栏盾牌图标重试（开始监听新端口时也会自动检测）。启动参数 `--no-firewall` 可关闭自动检测；也可手动运行 `host\allow_firewall.ps1`（需管理员）。
3. 确认已点击 `监听`；底部状态栏右侧应显示样本数和实时频率在增长（TCP 等手机连接成功后才会增长）。仍不行时临时退出电脑上的 VPN/代理 TUN 软件后重试。
4. Android 端只需 `INTERNET` 权限（已声明）；Android 16 本地网络保护是 opt-in，本 App `targetSdk 36` 不受额外限制。

## 数据格式

### 接收的网络流（与手机 `NetworkForwarder` 一致）
首包为注释头 `# sensor-forward stream v1.1, format=csv, fields=...`，之后每帧若干 CSV 行（11 列，上位机只取前 5 列）：

```
device_time_ms,seq,x_g,y_g,z_g,|a|_g,lin_x,lin_y,lin_z,steps,activity
```

### 录制文件 `raw.csv`
```
# sensor-forward host session v1
# device_time_ms,seq,x_g,y_g,z_g,host_time_ms
1797480147062,133,0.4326,-0.3022,1.1777,1797480147124
```
- `device_time_ms`：手环设备时间戳（毫秒，与手机端 CSV 的 `device_time_ms` 一致）
- `seq`：帧序号（可据此发现 UDP 丢帧）
- `x_g,y_g,z_g`：三轴原始加速度（g）
- `host_time_ms`：电脑收到该样本的本地时间（毫秒）

### `meta.json`
包含 `session / mode / host / port / started_at / ended_at / sample_count / duration_ms / estimated_hz / seq_gaps / lost_frames / raw_columns` 等。

### 标注文件 `annotations.csv`（开始索引 + 长度）
```
start_ms,end_ms,start_index,length,label,note
1797480000500,1797480002200,25,86,静止,站立
```
- `start_ms/end_ms`：标注区间的时间边界（设备绝对时间戳 ms；自动补全的「其他」为区间首/末样本时间戳）；
- `start_index`：**0 起始的样本索引（含）**，对应 `raw.csv` 中第 `start_index` 个数据样本（不含 `#` 注释行）；
- `length`：该标签包含的数据点数；样本切片为 `samples[start_index : start_index + length]`；
- 图表/选区仍按秒显示（如 `选区 0.500–2.200 s · 1.700 s · 86 点`）；标注文件不包含 `start_s/end_s/duration_s` 列，也不包含 `end_index` 列；
- 自动保存的 `annotations.csv` 只包含手动标注；点击「导出标注」时自动补全未标注区间的「其他」行，使索引区间覆盖全部样本（重叠的手动标注按并集计算间隙）；
- JSON 导出结构：`{session, t0_device_time_ms, sample_count, duration_s, exported_at, columns, index_convention, annotations:[{start_ms,end_ms,start_index,length,label,note}]}`，其中 `index_convention` 说明 `start_index` 从 0 开始且包含该样本、切片为 `data[start_index:start_index+length]`。

### 事件文件 `events.csv`（内部辅助工具）
```
# sensor-forward recording events v1
index,time_ms,label
25,1797480000500,事件
```
- 录制中按事件快捷键（默认 `E`）或点旗帜事件按钮追加一行：`index` 为打点时最后写入的样本索引（0 起始），`time_ms` 为对应的设备时间戳（ms，按主机时间微调），`label` 默认为「事件」；
- 只保存在会话目录，不参与 `annotations.csv` 与标注导出；无事件时只有表头，旧会话没有该文件也能正常加载。加载会话时读取并显示时间轴标记。

### 标签配置 `data/labels.json`
默认标签为「静止」「其他」；**「其他」作为默认背景标签固定显示在标签栏最后且不可选**，未手动标注的时间默认视为「其他」，图上仅以浅灰底表示（不显示文字），导出标注时自动补全「其他」区间使结果覆盖完整时间轴，无需手动标注。新增标签自动写入该文件并按背景亮度自动选择高对比度文字颜色（旧版本自动生成的 步行/跑步/上下楼 默认标签会在加载时清理，用户自己新增的标签保留）。

## 自测

```powershell
host\.venv\Scripts\python.exe -m unittest discover -s host/tests -v
host\.venv\Scripts\python.exe host\run.py --smoke --no-firewall --data-dir <临时目录>   # 启动界面 1.5s 后自动退出
```

