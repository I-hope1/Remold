文档类型：实测记录（机制状态以 [`docs/status.md`](../../../docs/status.md) 为准）

> 机制状态与残余风险以 [`docs/status.md`](../../../docs/status.md) 为准；本文只登记本探针的场景、判据与读数。
> 成因结论见 [`docs/serialization/01-ph-x08-phase0-triage.md`](../../../docs/serialization/01-ph-x08-phase0-triage.md)。

# PH-X08 Phase 0：`serialization-old-ois` 三方归因探针

回答一个唯一问题：concurrency 探针里 `serialization-old-ois` 的 `HAZARD`（反序列化出的对象新字段读到不确定值）
到底是 **JDK 序列化缓存 / JBR 上游 / Remold 实例初始化** 哪一侧。

```bash
bash tests/adversarial/serialization-triage/run.sh              # 测量（FINDING 记读数，不判红）
bash tests/adversarial/serialization-triage/run.sh --strict     # 门禁：每行必须与声明一致
bash tests/adversarial/serialization-triage/run.sh --list-modes # 场景名单（唯一来源来自探针本身）
bash tests/adversarial/serialization-triage/run.sh --only x03-same-ois --path raw
SERIAL_TRIAGE_REPEAT=2 bash tests/adversarial/serialization-triage/run.sh   # 复现稳定性
REBUILD=1 bash tests/adversarial/serialization-triage/run.sh    # 强制重建引擎+夹具+探针
```

## 1. 双路对照（判据核心）

同一份夹具、同一个 `Class` 对象，跑两条路，**每个（场景 × 路）一个独立 JVM**：

| 路 | 做什么 |
|:--|:--|
| `raw` | 只调 `Instrumentation.redefineClasses`，完全不经过 Remold |
| `remold` | 产品同一条链路：`ClassDiffUtil.diff → InitFix.transform → StageASkeleton.buildWithLiveConstructors → redefine → InitFix.afterRedefine → redefine` |

两路读数**不同** → 归因 Remold；**逐字相同** → 归因 JDK/上游。`run.sh` 是唯一裁判，它读子进程的 `OBS` 行。

## 2. 场景

| 场景 | 构造 | 声明（stale/fresh 对照） |
|:--|:--|:--|
| `x01-new-ois` | v1 写数据 → 热更 → **新建** OIS 读 | `EXPECTED_DEFAULT` |
| `x02-header-only` | 热更前建 OIS 只吃流头（描述符未解析）→ 热更 → 读 | `EXPECTED_DEFAULT` |
| `x03-same-ois` | 同一 OIS 先读**第 1 个**对象（描述符已解析）→ 热更 → 读第 2 个 | **`HAZARD`** / 新流 `EXPECTED_DEFAULT` |
| `x04-warm-osc` | 热更前 `ObjectStreamClass.lookup`/`getFields` 预热 → 热更 → 新 OIS 读 | `EXPECTED_DEFAULT` |
| `x05-new-data` | 热更后新建对象再序列化/反序列化 | `INITIALIZER_VALUE`（100） |
| `x03-no-uid` | `x03` 但夹具**不写** `serialVersionUID` | **`HAZARD`** / 新流 `INVALID_CLASS` |
| `x03-no-redefine` | 去触发对照：不做热更 | `NO-ADDED-FIELD` |
| `x03-irrelevant` | 换无关输入：只热更 `so.Decoy` | `NO-ADDED-FIELD` |

判定词：`EXPECTED_DEFAULT`（新增字段取类型默认，且旧字段完好——序列化规范规定的行为）、`INITIALIZER_VALUE`
（对象是热更后创建的，带 v2 初值，正确）、`NO-ADDED-FIELD`（对照：字段没被加上）、`HAZARD`（旧字段和/或新增字段
读错）、`INVALID_CLASS`（流被拒）、`INCONCLUSIVE`（前置不满足）、`CRASH`（harness/hs_err/超时）。

`--strict` 下 `HAZARD` 行也是 **`MATCHED`**：这不是"绿=没事"，汇总行会单独打印 `hazards=N` 与是哪几行。把
`HAZARD` 改成 `PASS` 会让这些行变成 `FINDING` → exit 1。

## 3. 防污染与反空转

- 每个场景一个 JVM；两路各一个 JVM；重复跑用 `SERIAL_TRIAGE_REPEAT`。
- **去触发**：`x03-no-redefine` 必须读不到新增字段（否则主判据没有判定力）。
- **换无关输入**：`x03-irrelevant` 只热更无关类，夹具必须仍是 v1。
- **同 JVM 新流对照**：`x03` 内热更后用**新建** OIS 读同一份字节，必须干净——把"类坏了"和"这条流坏了"分开。
- 未知模式 / 未知路 → exit 2（`INCONCLUSIVE`），不会回落成任何真实场景。
- 所有等待有界（`SERIAL_TRIAGE_TIMEOUT`，默认 180s）；判据只取反序列化对象的字段值；`ObjectStreamClass` 与字段
  偏移只作辅证并显式标注。

## 4. 产物

`results/logs/<scenario>-<road>.log`（`OBS <scenario>.<road>.*`）、`results/modes.txt`（场景名单，来自探针
`--list-modes`，因此脚本与探针不会漂移）。`results/` 与 `b/` 已 gitignore。
