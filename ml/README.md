# 动作识别模型（ml）

基于三轴加速度的手腕动作分类模型：当前支持 `静止` / `顺时针` / `逆时针` / `响指` / `上下晃动` / `其他` 六类，并支持通过标注数据直接扩展新类别。本目录包含数据加载、模型定义、训练评估、TorchScript 导出与离线回放；上位机通过 `host/sensor_host/action.py` 加载模型并实时显示识别结果。

## 目录

| 文件 | 说明 |
| --- | --- |
| `data.py` | 读取 `raw.csv` / `annotations.csv`、动态类别发现、重采样、标签编码、因果切片与纯度过滤 |
| `model.py` | 因果 TCN（`ActionTCN`）、原始输入封装（`RawInputClassifier`）、TorchScript 导出 |
| `train.py` | 动态类别训练、候选预设验证选择、全量重训并导出单个最优模型与评估报告 |
| `infer.py` | 加载导出的 TorchScript 模型、单会话逐帧回放验证 |
| `tests/` | 动态类别、重采样、切片、因果卷积、TorchScript 一致性与回放指标单元测试 |
| `requirements-xpu.txt` | 训练环境依赖（PyTorch XPU、NumPy、scikit-learn） |

模型产物默认输出到 `host/data/models/action/`，只保留运行所需的两个文件：

- `model.pt`：最终选中的单个 TorchScript 模型，输入原始 `[x, y, z, |a|, gap]` 窗口，内部完成归一化并输出所有类别的 logits。
- `config.json`：类别列表、颜色、采样率、窗口/步长/标签阈值、模型文件名与训练配置；不含本机路径或会话信息。

训练评估报告默认写到 `host/data/reports/action/`（本地运行目录，不随仓库提交）：

- `metrics.json` / `metrics.md`：候选预设验证指标、选中配置、导出校验与最终模型信息。

## 环境

要求 Python 3.12。

```powershell
python -m venv ml\.venv-xpu
ml\.venv-xpu\Scripts\python.exe -m pip install -r ml\requirements-xpu.txt
```

- `train.py --device auto`（默认）会先执行一次 XPU 矩阵乘法冒烟测试；Intel GPU（`torch+xpu`）可用时使用 XPU，不可用时自动回退 CPU。
- 可用 `--device xpu` 或 `--device cpu` 强制指定设备。
- 仅使用 CPU 训练时，安装 CPU 版 `torch`、`numpy`、`scikit-learn` 即可；`infer.py` 只需要 `torch` 和 `numpy`。

## 数据格式

输入为上位机录制目录（`host/data/sessions/<session>/`）：

- `raw.csv`：`device_time_ms,seq,x_g,y_g,z_g,host_time_ms`，顶部 `#` 注释行会被忽略。
- `annotations.csv`：`start_ms,end_ms,start_index,length,label,note`；按 `start_index + length` 对齐原始样本，未标注样本自动视为 `其他`。

### 动态类别

- 训练时扫描所有会话 `annotations.csv` 中出现的标签名；未标注区间统一归入 `其他`（始终作为最后一个类别）。
- 类别顺序优先取 `labels.json`（默认读取数据目录上一级的 `labels.json`，可用 `--labels-file` 指定）中的顺序，其余数据中出现的标签按名称排序追加。
- 新增动作类别只需在标注中使用新标签名并重新训练，无需修改 `ml/` 或上位机代码；模型输出维度、配置与上位机界面都会按类别数自动适配。
- 模型配色按类别顺序从浅色多巴胺色板自动分配；上位机据此生成圆环、列表色点以及自动加深的可读文字色。

## 预处理与切片

1. **重采样**：原始采样间隔可能不均匀（存在抖动与丢帧），统一重采样到 **25Hz（40ms/帧）**：
   - `x, y, z` 线性插值；
   - 附加 `|a| = sqrt(x²+y²+z²)` 与 `gap` 标记通道（局部原始采样间隔 > 0.15s 时 `gap=1`）；
   - 帧标签取时间最近的原始样本标签。
2. **因果窗**：窗长 **20 帧 = 0.8s**，窗口结束于当前帧，只使用当前及过去数据。
3. **训练切片**：
   - 默认步长 **5 帧 = 0.2s**，相邻窗口重叠 **75%**；部分候选预设使用更小的步长（如 2 帧）以增加短动作（如响指）的训练样本；
   - 窗口内最高类别占比 **≥ 60%** 才赋予该标签，否则作为歧义窗口在训练和评估中丢弃。
4. **逐帧推理/评估**：步长 1 帧（40ms），窗口重叠 95%。
5. **归一化**：前 4 个通道的均值和标准差从训练会话计算，`gap` 通道不归一化；统计量嵌入导出的 TorchScript 模型。
6. **数据增强**（仅训练）：每通道随机幅度增益 0.92–1.08，加高斯抖动（σ=0.04，归一化空间）。

## 模型与训练

- `ActionTCN`：因果深度可分离一维卷积 + 残差块，核长 5，膨胀率 `1, 1, 2, 4`；输出拼接最后时间步、全局平均和全局最大后接线性分类头，输出类别数由数据决定。
- 损失：类别加权交叉熵（权重按类别频率反比或平方根反比）+ 标签平滑 0.05；AdamW + 余弦退火；训练数据增强。
- 导出：包一层 `RawInputClassifier` 后转为 TorchScript，保存前校验导出模型与内存模型概率一致。

## 训练与模型选择

```powershell
ml\.venv-xpu\Scripts\python.exe -m ml.train
```

默认流程：

1. 加载 `host/data/sessions/` 下全部会话，发现类别并编码标签。
2. 划分会话级留出验证集：
   - 默认自动选择（保证每个类别都有验证样本，并在训练集中保留足够样本）；
   - 也可用 `--val-sessions 会话名1 会话名2 ...` 显式指定。
3. 依次训练候选预设（`--presets all` 默认全部）：

   | 预设 | 类别权重 | 训练步长 | epochs | batch | lr | dropout |
   | --- | --- | --- | --- | --- | --- | --- |
   | `inv_ce` | 频率反比 | 5 帧 | 160 | 64 | 1e-3 | 0.2 |
   | `sqrt_ce` | 频率反比平方根 | 5 帧 | 160 | 64 | 1e-3 | 0.2 |
   | `inv_ce_b128` | 频率反比 | 5 帧 | 160 | 128 | 1.5e-3 | 0.25 |
   | `sqrt_ce_s2` | 频率反比平方根 | 2 帧 | 140 | 128 | 1.5e-3 | 0.25 |

4. 在留出验证会话上计算每个候选的指标，按 **macro-F1 最高**（准确率次序）选出最佳预设。
5. 用选中的预设与随机种子在**全部会话**上重新训练最终模型，导出单个 `model.pt` 和 `config.json`；清理模型目录中旧的 `fold_*.pt` 等废弃权重。
6. 将候选与验证报告写入 `host/data/reports/action/`（不提交到仓库）。

常用参数：

- `--data-dir`：会话目录（默认 `host/data/sessions`）
- `--out-dir`：模型输出目录（默认 `host/data/models/action`）
- `--report-dir`：评估报告目录（默认 `host/data/reports/action`）
- `--labels-file`：决定类别顺序的 `labels.json`
- `--val-sessions ...`：指定留出验证会话
- `--presets all` 或 `inv_ce,sqrt_ce` 等逗号分隔候选
- `--device auto|xpu|cpu`
- `--results-md <path>`：可选，额外复制一份 Markdown 报告到指定路径

评估口径：

- 验证指标基于留出会话的周期 5 帧（0.2s）窗口，仅统计窗口纯度 ≥60% 的窗口；
- 每类报告 precision / recall / F1 / support 与混淆矩阵；macro-F1 只对验证集中有真实样本的类别平均；
- 最终模型在全部会话上训练，不再有独立留出集；泛化评估以候选阶段的留出验证指标为准。

## 单会话回放

```powershell
$session = "host\data\sessions\session_YYYYMMDD-HHMMSS"

# 回放一个会话（逐帧 40ms）
ml\.venv-xpu\Scripts\python.exe -m ml.infer --session $session

# JSON 输出（不含逐帧数组）
ml\.venv-xpu\Scripts\python.exe -m ml.infer --session $session --json
```

`--fold-index` 仅用于兼容旧版多折配置；当前单模型配置不需要该参数。

## 上位机接入

- 运行时代码：`host/sensor_host/action.py`。读取 `host/data/models/action/config.json` 的类别、颜色与 `model_file`，加载对应 TorchScript 模型（CPU 推理）；兼容旧版带 `folds` 的配置。
- 按与训练一致的规则在线重采样为 25Hz 并切 20 帧因果窗；流式重采样与 `ml/data.py` 离线重采样逐帧一致（由 `host/tests/test_action.py` 校验）。
- 监听启动后不会自动开启动作识别；录制与识别是监听的两个并列下游模式，目前互斥；停止监听会自动停止正在运行的下游模式。
- 实时推理按 25Hz 输出当前类别和各类别概率，界面轻量平滑并归一化后显示为单个圆环；只显示，不保存任何预测文件。
- 类别列表、圆环区段数、颜色、文字颜色均由模型配置/配色动态生成，扩展类别后无需改上位机代码。
- 上位机使用独立 CPU 虚拟环境 `host\.venv`，启动方式见 [`host/README.md`](../host/README.md)。

## 测试

```powershell
ml\.venv-xpu\Scripts\python.exe -m unittest discover -s ml/tests -t . -v
```
