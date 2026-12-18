# Sensor Forward 上位机

PC 端数据采集、录制、标注与动作识别显示工具。配合手机端 `sensor-forward-release.apk` 的「网络转发」功能，接收 Wi-Fi 发来的三轴加速度 CSV 流，实时显示波形，录制「时间戳 + 三轴原始数据」，在时间轴上标注动作区间并导出标注结果；同时可接入动作识别模型实时显示当前动作。

界面使用 CustomTkinter（亮色主题），波形使用 Matplotlib。

## 目录结构

```
host/
├─ run.py                     # 启动入口（--data-dir / --smoke / --no-firewall）
├─ allow_firewall.ps1         # 防火墙放行脚本（手动兜底；默认由应用申请 UAC 放行）
├─ requirements.txt           # customtkinter, matplotlib, numpy, torch (CPU)
├─ README.md
├─ sensor_host/
│  ├─ __init__.py
│  ├─ config.py               # 配色、路径、默认值、模型目录
│  ├─ protocol.py             # 手机 CSV 流解析、Sample / StreamParser / 丢帧统计
│  ├─ receiver.py             # 后台 UDP / TCP 监听线程
│  ├─ settings.py             # 持久化设置（事件快捷键）
│  ├─ icons.py                # 程序绘制的按钮与状态图标（PIL）
│  ├─ action.py               # 动作识别：TorchScript 折模型集成、25Hz 流式重采样、推理线程
│  ├─ session.py              # raw.csv + meta.json 录制、会话加载、标注 CSV/JSON 读写
│  ├─ labels.py               # 标签及颜色持久化
│  ├─ network_info.py         # 本机 WLAN 局域网 IP 检测
│  ├─ firewall.py             # Windows 防火墙规则检测与 UAC 放行
│  └─ app.py                  # CustomTkinter 主界面（实时监控 / 数据标注）
├─ tests/                     # 单元测试（协议、录制、标注、事件、防火墙、快捷键、动作识别运行时）
└─ data/
   ├─ models/action/          # 动作识别模型（model.pt + config.json）
   ├─ labels.json             # 标签列表及颜色（运行生成）
   ├─ settings.json           # 应用设置（运行生成）
   └─ sessions/               # 录制会话与标注（运行生成）
      └─ session_YYYYMMDD-HHMMSS/
         ├─ raw.csv           # 时间戳 + 三轴原始数据
         ├─ meta.json         # 会话元数据
         ├─ events.csv        # 录制事件标记（辅助标注）
         └─ annotations.csv   # 标注结果（自动保存）
```

录制会话、标签和设置属于本地运行数据，不随仓库提交；`data/models/action/` 为动作识别模型产物。

## 安装与启动

需要 Python 3.12。建议使用仓库内的独立虚拟环境 `host/.venv`：

```powershell
python -m venv host\.venv
host\.venv\Scripts\python.exe -m pip install -r host\requirements.txt
host\.venv\Scripts\python.exe host\run.py
```

可选参数：

```powershell
host\.venv\Scripts\python.exe host\run.py --data-dir D:\my_sessions   # 自定义录制/标注数据目录
host\.venv\Scripts\python.exe host\run.py --no-firewall               # 不自动检测/申请防火墙放行
host\.venv\Scripts\python.exe host\run.py --smoke                     # 启动界面 1.5s 后自动退出
```

`--data-dir` 只覆盖录制、标注、标签和设置的数据目录；动作识别模型始终从 `host/data/models/action/` 加载。

## 界面与使用

### 界面布局

- **右上角状态图标**：监听、录制、识别三个图标，悬停显示名称与开启/关闭状态；灰色为关闭，蓝/红/紫为开启。
- **左侧栏**：
  - `接收`：UDP/TCP 选择、监听地址与端口、`监听` 按钮；下方显示本机 WLAN IP 和防火墙状态，盾牌图标可手动申请放行。
  - `录制 / 识别`：两个并列的模式按钮；下方一排为 `自动加载`、事件快捷键按钮（旗帜图标 + 当前快捷键）和改键按钮（键盘图标）。
  - `动作识别`：仅在识别开启时显示（位于 `录制 / 识别` 与会话之间）。左侧为类别列表（色点、类别名、百分比），右侧为单个圆环（按归一化后的类别概率分色区段，圆心显示当前动作与置信度，文字颜色与对应类别一致）；停止识别后隐藏。类别列表、圆环区段与颜色均由模型配置动态生成，后续增加类别无需改界面代码。
  - `会话`：会话列表、刷新/加载/删除三个图标按钮、`打开 CSV`。
- **右侧「实时监控」**：顶部指标条（|a|、X、Y、Z、速率、样本数）；下方 X/Y/Z 三轴波形（最近 12 秒，按可见峰值自动缩放，下限 0.25 g）。
- **右侧「数据标注」**：标注工具栏、标注列表与波形交互。
- **底部状态栏**：左侧为操作提示，右侧显示当前协议、地址、样本数和实时频率。

### 使用流程

1. **手机端**：在「转发」页选择 UDP 或 TCP，目标主机填电脑的局域网 IP，端口默认 `9000`，开启网络转发；手环开始采样后手机持续发送数据。
2. **开始监听**：上位机「接收」中选择相同协议与端口，点击 `监听`。开始监听不会自动开启录制或动作识别。
3. **录制**：监听中点击 `录制`，按钮变为 `停止录制`，数据写入 `data/sessions/session_*/raw.csv`；录制中可按事件快捷键（默认 `E`）或点击旗帜事件按钮打事件标记，写入 `events.csv`。点击 `停止录制` 后生成 `meta.json`，默认自动加载到「数据标注」页。
4. **动作识别**：监听中且未录制时点击 `识别`，按钮变为 `停止识别`，左侧栏在会话上方显示 `动作识别` 卡片：左侧类别列表（标签与百分比）、右侧单个多色概率圆环、圆心的当前动作与置信度。识别只显示，不保存预测文件。
5. **数据标注**：加载会话或手机导出的 CSV 后进行拖拽框选、编辑、导出（见下文）。
6. **会话管理**：加载、刷新、删除会话或打开手机 CSV。

### 录制 / 识别模式规则

- `录制` 与 `识别` 都是监听的下游模式，目前**互斥**，不能同时开启。
- 未监听时两个按钮均禁用；开始监听后均可用。
- 录制中：`识别` 禁用（悬停提示“录制中不可用”）；录制选项（`自动加载`、事件按钮、改键按钮）可用；事件快捷键仅在录制中能标记事件。
- 识别中：`录制` 及录制选项禁用（提示“识别中不可用”）。
- 停止监听时，正在运行的录制或识别会自动停止。
- 再次开始监听不会自动恢复识别或录制。
- 动作识别模型缺失或加载失败时，`识别` 按钮保持禁用（提示“模型未加载”），录制与标注功能不受影响。

### 动作识别说明

- 运行时位于 `sensor_host/action.py`，在后台线程执行 CPU 推理，逐帧输出不阻塞界面。
- 输入按训练时的相同规则在线重采样为 25Hz（40ms/帧），切 0.8 秒因果窗（20 帧），附加 `|a|` 与采样缺失标记通道。
- 加载 `data/models/action/config.json` 中 `model_file` 指定的 TorchScript 模型；归一化统计量已嵌入模型文件。类别列表 `classes` 与配色 `colors` 完全由配置驱动。
- 当前仓库随附模型支持七类：`静止 / 顺时针 / 逆时针 / 响指 / 上下晃动 / 左转手腕 / 右转手腕`（顺序以 `config.json` 为准）。训练与识别时，未标注区间及标注为 `其他` 的区间统一视为默认状态 `静止`，原始标注文件保持不变。
- 新增类别只需重新训练模型并替换 `model.pt` / `config.json`，无需修改上位机代码。
- 刚开启时需累积 0.8 秒输入上下文（界面显示 `…`），之后约 25Hz 输出当前类别、置信度和各类别概率圆环；输出对应的时间窗由 `config.json` 的 `label_window_frames` 决定。概率做轻量平滑，并在显示前归一化（百分比取整后合计为 100%）。
- **只显示，不保存**：不生成预测 CSV，不修改 `raw.csv`、`annotations.csv`、`events.csv`。

### 数据标注操作

在「数据标注」页可直接操作波形：

- **拖拽框选**：在任意波形上按住左键拖拽画出时间选区。已有标注区域受保护——新选区不会覆盖已标注区间，拖过标注时自动截断在标注边界（保留 1ms 保护带避免共用边界样本）；从标注内部向外拖拽只选中旁边的空白区间。拖动选区**边缘**调整起止、拖动选区**内部**整体平移时同样不能越过相邻已有标注；选区边界显示方形手柄，鼠标靠近边缘/内部会切换光标。
- **快速标注**：点击标签胶囊或按数字键 `1–9` 选择标签（`+` 图标新增标签），按 `Enter` 或点「添加标注」提交；随后可继续拖拽下一个区间。
- **编辑已有标注**：单击图上标注或表格行选中（同步到手柄、输入框和备注）；拖动边界/内部直接修改区间，点击其它标签胶囊改标签，按 `Enter` 或「更新标注」提交；双击表格行放大到该标注。
- **删除与撤销**：`Delete/BackSpace` 或工具栏垃圾桶图标删除选中标注（无弹窗，可连续删除）；清空图标删除全部标注；`Ctrl+Z` 撤销最近一次增删改。
- **缩放平移**：鼠标滚轮以光标为中心缩放时间轴；右键按住拖动平移；`0` 或全览图标恢复全范围；缩放后波形按可见窗口自动重采样和量程。
- **事件辅助**：录制时记录的事件在图上显示为橙色虚线和 `E1/E2…` 标记，悬停显示序号与时间；拖拽选区边界靠近事件时自动吸附到事件时间。事件仅作参考，不写入标注文件，也不影响导出。
- `Esc` 清除当前选区；起/终数值框可用于精确微调；所有修改自动保存到会话目录 `annotations.csv`。
- **导出标注**：可另存为 CSV（UTF-8-SIG）或 JSON，未手动标注区间自动补为 `其他`。
- **改键**：点击键盘图标进入按键捕获，支持单键或 `Ctrl` / `Shift` / `Alt` 组合键；`Esc` 取消，6 秒超时自动取消；设置持久化到 `data/settings.json`。

### 会话管理 / 打开 CSV

- 会话列表双击或点击文件夹图标加载选中会话。
- 刷新图标重新扫描 `data/sessions/`。
- 垃圾桶图标（或列表选中后按 `Delete`）删除选中会话：弹窗确认后删除整个会话目录（`raw.csv / meta.json / events.csv / annotations.csv`），不可恢复；正在查看的会话被删后自动清空标注页；正在录制的会话不可删除。
- `打开 CSV` 可直接打开手机端导出的 `sensor-*.csv`（自动忽略多余列，标注保存为同目录 `<文件名>_annotations.csv`）。

界面图标按钮和禁用按钮在鼠标悬停时会显示简洁提示。

## 局域网连接与防火墙

1. **本机 IP**：左侧「接收」会自动检测并显示本机 WLAN 局域网 IP，手机「目标主机」必须填写该 IP，不要填写 VPN（如 FlClash、Tailscale）、VMware 等虚拟网卡地址。手机与电脑需连接同一 Wi-Fi，且路由器未开启 AP 隔离。
2. **Windows 防火墙**：上位机会在启动及切换监听端口时检查对应 TCP/UDP 入站规则（Private/Domain），缺失时自动弹出一次 UAC 管理员授权，确认后添加规则。侧栏防火墙状态显示检测/等待授权/已放行/已关闭；取消授权或更换端口后可点击盾牌图标重试。`--no-firewall` 可关闭自动检测；也可手动以管理员身份运行 `host\allow_firewall.ps1`。
3. **确认监听**：点击 `监听` 后，底部状态栏右侧的样本数应增长（TCP 需等手机连接成功后才增长）。若仍无数据，可临时退出 VPN/代理 TUN 软件后重试。
4. Android 端只需 `INTERNET` 权限；Android 16 的本地网络保护为 opt-in，本应用 `targetSdk 36` 不受额外限制。

## 数据格式

### 接收的网络流

与手机 `NetworkForwarder` 一致。首包为注释头 `# sensor-forward stream v1.1, format=csv, fields=...`，之后每帧一行或多行 CSV（11 列，上位机读取前 5 列）：

```
device_time_ms,seq,x_g,y_g,z_g,|a|_g,lin_x,lin_y,lin_z,steps,activity
```

### 录制文件 `raw.csv`

```
# sensor-forward host session v1
# device_time_ms,seq,x_g,y_g,z_g,host_time_ms
1797480147062,133,0.4326,-0.3022,1.1777,1797480147124
```

- `device_time_ms`：手环设备时间戳（毫秒）
- `seq`：帧序号（用于发现丢帧）
- `x_g,y_g,z_g`：三轴原始加速度（g）
- `host_time_ms`：电脑收到该样本的本地时间（毫秒）

### `meta.json`

包含 `session / mode / host / port / started_at / ended_at / sample_count / duration_ms / estimated_hz / seq_gaps / lost_frames / raw_columns` 等。

### 标注文件 `annotations.csv`

```
start_ms,end_ms,start_index,length,label,note
1797480000500,1797480002200,25,86,静止,站立
```

- `start_ms/end_ms`：标注区间时间边界（设备绝对时间戳 ms；自动补全的「其他」为首/末样本时间戳）。
- `start_index`：0 起始的样本索引（含），对应 `raw.csv` 中第 `start_index` 个数据样本（不含 `#` 注释行）。
- `length`：该标签包含的数据点数；样本切片为 `samples[start_index : start_index + length]`。
- 图表与选区按秒显示；标注文件不包含 `start_s/end_s/duration_s` 列，也不包含 `end_index` 列。
- 自动保存的 `annotations.csv` 只包含手动标注；导出时自动补全未标注区间的 `其他` 行，使索引区间覆盖全部样本。
- JSON 导出结构：`{session, t0_device_time_ms, sample_count, duration_s, exported_at, columns, index_convention, annotations:[{start_ms,end_ms,start_index,length,label,note}]}`。

### 事件文件 `events.csv`（辅助）

```
# sensor-forward recording events v1
index,time_ms,label
25,1797480000500,事件
```

- 录制中按事件快捷键或点击旗帜按钮追加一行；`index` 为最后写入的样本索引（0 起始），`time_ms` 为对应设备时间戳（ms，按主机时间微调），`label` 默认为「事件」。
- 只保存在会话目录，不参与 `annotations.csv` 与标注导出；没有事件时只有表头。

### 标签配置 `data/labels.json`

- 默认标签为 `静止`、`其他`；**`其他` 作为默认背景标签固定在标签栏最后且不可选**。
- 未手动标注的时间默认视为 `其他`，图上仅以浅灰底表示；导出标注时自动补全 `其他` 区间。
- 新增标签自动写入该文件，并按背景亮度选择高对比度文字颜色。

## 测试

```powershell
host\.venv\Scripts\python.exe -m unittest discover -s host/tests -v
host\.venv\Scripts\python.exe host\run.py --smoke --no-firewall --data-dir <临时目录>
```
