# 动作识别模型（ml）

基于三轴加速度的手腕动作分类模型：`静止` / `其他` / `顺时针` / `逆时针`。本目录包含数据处理、模型定义、训练评估、TorchScript 导出与离线回放；上位机通过 `host/sensor_host/action.py` 加载模型并实时显示识别结果。

## 目录

| 文件 | 说明 |
| --- | --- |
| `data.py` | 读取 `raw.csv` / `annotations.csv`、重采样、完整四类标签、因果切片与标签纯度过滤 |
| `model.py` | 因果 TCN（`ActionTCN`）、原始输入封装（`RawInputClassifier`）、TorchScript 导出 |
| `train.py` | 按会话留一交叉验证（LOSO）、XPU/CPU 训练、导出折模型与评估报告 |
| `infer.py` | 加载 TorchScript 折模型集成、单会话逐帧回放验证 |
| `tests/` | 重采样、切片、因果卷积、TorchScript 一致性与回放指标单元测试 |
| `requirements-xpu.txt` | 训练环境依赖（PyTorch XPU、NumPy、scikit-learn） |

模型产物默认输出到 `host/data/models/action/`：

- `fold_*.pt`：TorchScript 折模型，输入原始 `[x, y, z, |a|, gap]` 窗口，内部完成归一化并输出四类 logits。
- `config.json`：类别、颜色、采样率、窗口/步长/标签阈值，以及 `folds`（参与集成的折模型文件列表和元数据）。
- `metrics.json` / `metrics.md`：训练生成的评估结果（本地产物）。

上位机实时集成使用 `config.json` 中 `folds` 列出的全部折模型，对 softmax 概率取平均。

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

## 预处理与切片

1. **重采样**：原始采样间隔可能不均匀（存在抖动与丢帧），统一重采样到 **25Hz（40ms/帧）**：
   - `x, y, z` 线性插值；
   - 附加 `|a| = sqrt(x²+y²+z²)` 与 `gap` 标记通道（局部原始采样间隔 > 0.15s 时 `gap=1`）；
   - 帧标签取时间最近的原始样本标签。
2. **因果窗**：窗长 **20 帧 = 0.8s**，窗口结束于当前帧，只使用当前及过去数据。
3. **训练切片**：
   - 步长 **5 帧 = 0.2s**，相邻窗口重叠 **75%**；
   - 窗口内最高类别占比 **≥ 60%** 才赋予该标签，否则作为歧义窗口在训练和评估中丢弃。
4. **逐帧推理/评估**：步长 1 帧（40ms），窗口重叠 95%。
5. **归一化**：前 4 个通道的均值和标准差只从训练折会话计算，`gap` 通道不归一化；统计量嵌入每折 TorchScript 模型。
6. **数据增强**（仅训练）：每通道随机幅度增益 0.92–1.08，加高斯抖动（σ=0.04，归一化空间）。

## 模型与训练

- `ActionTCN`：因果深度可分离一维卷积 + 残差块，核长 5，膨胀率 `1, 1, 2, 4`；输出拼接最后时间步、全局平均和全局最大后接线性分类头，参数量 **16,772**。
- 训练：类别频率反比加权交叉熵 + 标签平滑 0.05；AdamW + 余弦退火；默认 160 轮、batch 64、lr 1e-3、weight decay 1e-3、dropout 0.2。
- 导出：每折包一层 `RawInputClassifier` 后转为 TorchScript，保存前校验导出模型与内存模型概率一致。
- 实时集成：对全部折模型的 softmax 概率取平均。

## 训练与评估

```powershell
ml\.venv-xpu\Scripts\python.exe -m ml.train
```

- 默认数据目录 `host/data/sessions/`，产物目录 `host/data/models/action/`；可用 `--data-dir`、`--out-dir` 覆盖。
- 每次训练开始会清理产物目录中旧的 `fold_*.pt`，避免残留模型被集成加载。
- 可选参数：`--epochs`、`--batch-size`、`--lr`、`--weight-decay`、`--dropout`、`--seed`、`--no-augment`、`--results-md <path>`。
- 采用**按会话留一交叉验证（LOSO）**：每折完整留出一个会话作为测试集，归一化与训练只使用其余会话，不做随机窗口切分。
- 若留出会话包含某类别、而训练会话完全没有该类别窗口，该折会跳过并记录在 `config.json` / `metrics.json` 中，不参与集成。
- 评估口径：
  - **窗口多数标签**：每 0.2s 取窗，对纯度 ≥60% 的窗口比较预测与窗口多数标签；
  - **逐帧（窗口多数标签）**：每 40ms 输出，对当前窗纯度 ≥60% 的帧比较预测与窗口多数标签；
  - **逐帧（帧真值）**：每 40ms 输出，与窗口结束帧的真实标签比较；该口径包含因果窗的过渡延迟（动作切换后约 0.48s 达到 60% 窗占比）。

评估结果写入产物目录的 `metrics.json` 与 `metrics.md`。

## 单会话回放

```powershell
$session = "host\data\sessions\session_YYYYMMDD-HHMMSS"

# 用全部折模型集成回放
ml\.venv-xpu\Scripts\python.exe -m ml.infer --session $session

# 只用指定折模型（例如查看该会话作为留出集时的折外结果）
ml\.venv-xpu\Scripts\python.exe -m ml.infer --session $session --fold-index 0

# JSON 输出（不含逐帧数组）
ml\.venv-xpu\Scripts\python.exe -m ml.infer --session $session --fold-index 0 --json
```

集成回放包含训练过该会话的折模型，只用于核对推理链路；跨会话指标以 LOSO 折外结果为准。

## 上位机接入

- 运行时代码：`host/sensor_host/action.py`。加载 `host/data/models/action/config.json` 中的全部折模型（TorchScript，CPU 推理，概率平均），按与训练一致的规则在线重采样为 25Hz 并切 20 帧因果窗。
- 流式重采样与 `ml/data.py` 离线重采样逐帧一致（由 `host/tests/test_action.py` 校验）。
- 监听启动后不会自动开启动作识别；录制与识别是监听的两个并列下游模式，目前互斥；停止监听会自动停止正在运行的下游模式。
- 实时推理按 25Hz 输出当前类别和四类概率，界面轻量平滑显示；只显示，不保存任何预测文件。
- 上位机使用独立 CPU 虚拟环境 `host\.venv`，启动方式见 [`host/README.md`](../host/README.md)。

## 测试

```powershell
ml\.venv-xpu\Scripts\python.exe -m unittest discover -s ml/tests -t . -v
```
