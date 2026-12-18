# 动作识别模型（ml）

手环三轴加速度 → 实时动作分类（静止 / 其他 / 顺时针 / 逆时针）的训练与推理核心。模型训练、导出与离线回放在此目录；上位机 `host/` 已接入实时逐帧显示（只显示，不保存预测文件）。

## 目录

| 文件 | 说明 |
| --- | --- |
| `data.py` | 读取 `raw.csv` / `annotations.csv`、25Hz 重采样、完整四类标签、因果切片与纯度过滤 |
| `model.py` | 因果 TCN（`ActionTCN`）、原始输入封装（`RawInputClassifier`）、TorchScript 导出 |
| `train.py` | 按会话留一交叉验证（LOSO）、XPU/CPU 训练、导出每折模型与评估报告 |
| `infer.py` | 加载 TorchScript 折模型集成、单会话逐帧回放验证 |
| `tests/` | 重采样/切片/因果卷积/TorchScript 一致性/回放指标单元测试 |
| `RESULTS.md` | 最近一次训练的完整报告（由 `train.py --results-md ml/RESULTS.md` 生成） |

模型产物默认写到 `host/data/models/action/`（已被仓库跟踪，可直接在项目里看到；录制数据 `host/data/sessions/` 仍被忽略）：

- `fold_0.pt` … `fold_5.pt`：训练好的折模型（TorchScript，输入原始 `[x, y, z, |a|, gap]` 窗口，内部完成归一化并输出 4 类 logits）
- `config.json`：类别、颜色、采样率、窗口/步长/标签阈值、每折的留出会话、归一化统计量、指标摘要
- `metrics.json` / `metrics.md`：每折与汇总评估结果

## 环境（独立 XPU 虚拟环境）

要求 Python 3.12。当前 `ml/.venv-xpu` 已创建并验证 Intel Arc 140T XPU 可用；换机器时按下面步骤重建：

```powershell
cd C:\Data\Code\miband
python -m venv ml\.venv-xpu
ml\.venv-xpu\Scripts\python.exe -m pip install -r ml\requirements-xpu.txt
```

- `train.py --device auto`（默认）会先做一次 XPU 矩阵乘法冒烟测试；通过则用 Intel GPU（`torch 2.7.1+xpu`），不可用则自动回退 CPU。
- 强制设备：`--device xpu` 或 `--device cpu`。
- 推理只需要 `torch` + `numpy`；`infer.py` 不依赖 scikit-learn。

## 数据处理与切片

1. **标签**：四个固定类别 `静止 / 其他 / 顺时针 / 逆时针`；`annotations.csv` 按 `start_index + length` 映射到原始样本，未标注样本自动为 `其他`。
2. **重采样**：原始采样中位间隔约 23ms、p90 约 90ms（有效约 26Hz），统一重采样到 **25Hz（40ms/帧）**：
   - `x, y, z` 线性插值；
   - 附加 `|a| = sqrt(x²+y²+z²)` 与 `gap` 标记通道（局部原始采样间隔 > 0.15s 时 `gap=1`）；
   - 帧标签取时间最近的原始样本标签。
3. **窗口**：
   - 因果窗 **20 帧 = 0.8s**（`frames[e-19 : e+1]`，只用当前及过去）；
   - 训练步长 **5 帧 = 0.2s**，相邻窗口重叠 **75%**；
   - 窗口内最高类别占比 **≥ 60%** 才赋该标签，否则记为歧义窗口并在训练/评估中丢弃；
   - 逐帧推理/评估时步长为 1 帧（40ms），窗口重叠 95%。
4. **归一化**：前 4 个通道的均值和标准差只从训练折会话计算；`gap` 通道不归一化。统计量随每折 TorchScript 模型一起保存。
5. **数据增强**（仅训练）：每通道随机幅度增益 0.92–1.08，加高斯抖动（σ=0.04，已归一化空间）。

## 模型

- `ActionTCN`：因果深度可分离一维卷积 + 残差块，核长 5，膨胀率 `1, 1, 2, 4`；输出取最后时间步、全局平均和全局最大拼接后接线性分类头。
- 参数量 **16,772**，CPU/XPU 单窗推理约 1ms 量级，满足 25Hz 逐帧推理。
- 训练：加权交叉熵（按训练折类别频率反比加权）+ 标签平滑 0.05；AdamW；余弦退火；160 轮，batch 64，lr 1e-3，weight decay 1e-3，dropout 0.2；每折固定随机种子。
- 导出：每折包一层 `RawInputClassifier` 后再 TorchScript，保存前验证与内存模型概率一致（误差 < 1e-6，argmax 一致）。
- 实时集成：对 `config.json` 中所有训练好的折模型概率取平均（当前为 6 个折模型：`fold_0` … `fold_5`）。

## 训练与验证

```powershell
cd C:\Data\Code\miband
ml\.venv-xpu\Scripts\python.exe -m ml.train --results-md ml/RESULTS.md
```

- 默认数据目录 `host/data/sessions/`，产物目录 `host/data/models/action/`；可用 `--data-dir`、`--out-dir` 覆盖。
- 每次训练开始会清理产物目录里旧的 `fold_*.pt`，避免残留模型被集成加载；请保留 `host/data/models/action/` 目录随仓库更新。
- 采用**按会话留一交叉验证（LOSO）**：每折完整留出一个会话测试，归一化与训练只用其余会话，不做随机窗口切分。
- 若留出会话包含某个类别、而其余训练会话完全没有该类别窗口，该折会跳过并记录在 `config.json` 的 `training.skipped_folds` / `metrics.json` 中，不参与集成。

### 当前数据与结果说明

最近一次训练见 [`RESULTS.md`](RESULTS.md)（生成时间 2026-12-18 12:18，6 组会话全部参与留一验证）。核心结果：

| 口径 | 样本数 | 准确率 | macro-F1 |
| --- | --- | --- | --- |
| 窗口多数标签（0.2s 步长，纯度≥60%，折外推） | 1803 | 0.783 | 0.800 |
| 逐帧，对应当前窗多数标签（40ms 步长，折外推） | 9027 | 0.785 | 0.803 |
| 逐帧，对应窗末帧真实标签（40ms 步长，含过渡延迟） | 10306 | 0.575 | 0.589 |

窗口多数标签下各类别：静止 F1 0.723（support 380）、其他 F1 0.725（support 718）、**顺时针 F1 0.863（support 366）、逆时针 F1 0.890（support 339）**。顺时针和逆时针的召回率分别为 0.866 / 0.882，混淆主要发生在静止与其他之间，以及部分其他/过渡窗口，顺逆互相混淆很少（顺时针→逆时针 3 个窗口，逆时针→顺时针 13 个窗口）。

**数据变化与标签修正记录**：

- 原始 4 组数据中，`session_20261218-101633`（原标「顺时针」）与 `session_20261218-103425`（「逆时针」）的旋转轨迹在传感器坐标/重力手性上几乎相同，而 `session_20261218-103738`（「顺时针」）旋转方向相反且独特；原始标签下顺/逆时针跨会话测试接近反向。
- 经确认，已将 `host/data/sessions/session_20261218-101633/annotations.csv` 中 25 段旋转标注由「顺时针」改为「逆时针」。
- 新补采的两组：`session_20261218-115744`（顺时针 30 段）和 `session_20261218-120237`（顺时针 25 段、逆时针 4 段、静止 8 段）。新数据里顺时针的旋转手性与 `103738` 一致，与逆时针相反；6 组会话现在顺/逆各方向都有足够的训练样本，全部 6 折均可做留一验证。
- 虽然顺、逆时针的三轴波形整体形态相似，但模型能够利用相位/手性等时序差异区分方向：折外推 F1 分别为 0.863 / 0.890，因此**保留四分类，不做“顺时针+逆时针→转圈”的合并**；原始标注未改动。
- 后续提升空间：静止与其他两类 F1 约 0.72，仍是主要误差来源，可继续补充带清晰“其他/过渡/静止”标注的会话；新补采的两组 CW 会话（折 4、5）单折 macro-F1 低于早期折，主要也是静止/其他混淆，方向本身识别正常。

## 回放验证

```powershell
# 用全部训练好的折模型集成回放一个会话
ml\.venv-xpu\Scripts\python.exe -m ml.infer --session host/data/sessions/session_20261218-101633

# 只用指定折模型（例如查看该会话留出时的无泄漏结果）
ml\.venv-xpu\Scripts\python.exe -m ml.infer --session host/data/sessions/session_20261218-101633 --fold-index 0

# JSON 指标输出
ml\.venv-xpu\Scripts\python.exe -m ml.infer --session host/data/sessions/session_20261218-101633 --fold-index 0 --json
```

说明：集成回放包含“训练过该会话的折模型”，结果只能用于核对推理链路/看效果；跨会话泛化指标以 `RESULTS.md` 中的 LOSO 折外推结果为准。

## 单元测试

```powershell
ml\.venv-xpu\Scripts\python.exe -m unittest discover -s ml/tests -t . -v
```

## 上位机接入（已实现）

- 上位机运行时位于 `host/sensor_host/action.py`：加载 `host/data/models/action/` 的 6 个折模型（TorchScript，CPU 推理，概率平均），按与训练一致的规则在线重采样为 25Hz 并切 20 帧因果窗；流式重采样输出与 `ml/data.py` 离线重采样逐帧一致（见 `host/tests/test_action.py`）。
- 监听启动后**不会**自动开启动作识别；录制与识别是监听的两个并列下游，各自独立开关，当前互斥（录制中不可开启识别，识别中不可开启录制）；停止监听时自动停止下游。
- 实时推理按 25Hz 逐帧输出当前类别与四类概率，界面轻量平滑显示；**只显示，不保存任何预测文件**。
- 模型目录为 `host/data/models/action/`，按 `config.json` 的折列表加载全部折模型；上位机使用独立 CPU 虚拟环境 `host/.venv`，启动方式见 `host/README.md`。
