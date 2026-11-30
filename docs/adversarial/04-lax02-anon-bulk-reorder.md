# LA-X02 实测记录 · 100 个相似匿名类大规模重排的逐实例业务校验

> **文档类型**：实测记录（只登记读数与口径；实现状态以 [`docs/status.md`](../status.md) 为准）

本文件登记探针 `tests/adversarial/anon-bulk` 的口径与读数。它不判断匿名类拓扑对齐实现是否正确，也不登记
交付状态；探针本身怎么跑、控制项如何具备杀伤力见 [`../../tests/adversarial/anon-bulk/README.md`](../../tests/adversarial/anon-bulk/README.md)。

## 1. 口径

- **判定终局**：对每个在热更前就已存在的匿名类实例调用它自己的业务方法 `Probe.tag()`，读回该实例
  自己报告的身份。期望值只来自**生成源码**（每个逻辑 id 在新旧两版里的字面量），**不来自对齐器的
  `renameMap`/`stats`/日志**——把对齐器的决定当作期望值会让任意映射自我证明（该错误形态本批次实测
  踩过一次：旧口径下 `bulk-edit-distinct` 曾以 `crossPaired=99` 判绿）。
- **可接受的两种终局**：该实例仍跑它自己的旧方法体（对齐器拒绝配对，fail-closed），或跑它**自己**
  对应的新方法体。跑任何**别的**匿名类的方法体都记为 `foreign`，是硬失败。
- **物理类名 `Host$N`、Tier 计数、`renameMap` 大小、日志行只作为诊断读数**，不参与判定。
- 夹具由**真实 javac**（运行期 `ToolProvider`）编译真实 Java 源码得到，`Host$N` 编号由 javac 自己
  分配；重排是固定种子下的确定性洗牌，不是手写交换。

## 2. 场景与读数（seed 1 / 7 / 42；`bash tests/adversarial/anon-bulk/run.sh --strict`）

`live` = 热更前建立并保活的实例数；`wrong` = 报出别的匿名类身份的实例数（必须 0）；`T1`/`T3` = 对齐器
自报的 Tier 命中数（仅诊断）；`ambig` = 歧义候选对数；`refused` = 成孤儿、保持旧体的旧类数；`newSlot` =
未配对新类数；`newBody` = 跑着与出生时不同文本的实例数。

| 场景 | seed | live | wrong | T1 | T3 | ambig | refused | newSlot | newBody | 判定 |
|:--|--:|--:|--:|--:|--:|--:|--:|--:|--:|:--|
| bulk-reorder-t1 | 1 / 7 / 42 | 100 | 0 | 100 | 0 | 0 | 0 | 0 | 0 | 绿 |
| bulk-reorder-modified | 1 | 100 | 0 | 60 | 0 | 80 | 40 | 40 | 0 | 绿 |
| bulk-reorder-modified | 7 | 100 | 0 | 77 | 0 | 46 | 23 | 23 | 0 | 绿 |
| bulk-reorder-modified | 42 | 100 | 0 | 68 | 0 | 64 | 32 | 32 | 0 | 绿 |
| bulk-delete | 1 / 7 / 42 | 100 | 0 | 85 | 0 | 0 | 15 | 0 | 0 | 绿 |
| bulk-prepend | 1 / 7 / 42 | 100 | 0 | 100 | 0 | 0 | 0 | 10 | 0 | 绿 |
| bulk-edit-distinct | 1 | 100 | 0 | 60 | 40 | 0 | 0 | 0 | 40 | 绿 |
| bulk-edit-distinct | 7 | 100 | 0 | 77 | 23 | 0 | 0 | 0 | 23 | 绿 |
| bulk-edit-distinct | 42 | 100 | 0 | 68 | 32 | 0 | 0 | 0 | 32 | 绿 |
| bulk-multi-round | 1 / 7 / 42 | 100→400 | 0 | — | — | — | — | — | 0 | 绿（22 项检查） |
| bulk-no-redefine（去触发） | 1 / 7 / 42 | 100 | 0 | 100 | 0 | 0 | 0 | 0 | — | 绿 |
| bulk-irrelevant（无关输入） | 1 / 7 / 42 | 100 | 0 | 100 | 0 | 0 | 0 | 0 | — | 绿 |

## 3. 已观测结论（只写读数）

1. 100 个同形匿名类整体重排后，旧实例逐个报回**自己**的身份，`foreign=0`（3 个种子一致）。
2. 同时改方法体时（`bulk-reorder-modified`），对齐器只配对身份仍然可证的 60/77/68 个，其余成为孤儿并
   保持旧体；`wrong` 仍为 0——即"改体 + 重排"的不可证部分走的是拒绝，而不是猜测。
3. 当结构本身携带身份证据时（`bulk-edit-distinct`，拓扑签名由逻辑 id 决定），改过体也能被 Tier 3 正确
   配回：40/23/32 个实例跑的是**自己**的新体，`foreign=0`。
4. 删除 15 个旧类、前插 10 个新类后，前插不改变任何旧实例的身份读数（`newSlot=10`，100 个旧槽位全部
   配对正确，`foreign=0`）。
5. 三轮连续重排（`bulk-multi-round`，累计 400 个实例）每轮后的身份读数都正确，`foreign=0`。
6. 两个控制项都具杀伤力：去掉 `redefineClasses`、或只重定义一个无关类时，所有实例仍报旧体，而上面的
   `newBody` 读数即来自真实重定义。

## 4. 变异检查（`bash tests/adversarial/anon-bulk/mutation-check.sh`）

纯新增测试批次不能改产品代码，因此把变异打在本探针自己的管线上，用来证明判定不是空转：

| 变异 | 注入内容 | 期望 | 实测 |
|:--|:--|:--|:--|
| M1 | 把第一个槽位的字节换成第二个槽位的类文件（重命名回该槽位名，JVM 合法），即"静默错配" | `bulk-reorder-t1` 判红 | `ORACLE-BROKEN`，exit 1 |
| M2 | 跳过 `redefineClasses` 调用（热更根本没到达对象） | `bulk-edit-distinct` 判红 | `ORACLE-BROKEN`，exit 1 |

两次变异后源码按原字节恢复（脚本内置 `sha256` 校验）。

## 5. 未覆盖（口径边界）

- 实例方法（非静态）里的匿名类、捕获外部状态的匿名类、匿名类内部再嵌套匿名类作为被重排集合、接口/枚举
  作为宿主、Kotlin 匿名对象——这些会改变字段表或 `EnclosingMethod` 属性，各自需要独立场景。
- 本探针直接调 `AnonClassAligner.align` + `Instrumentation.redefineClasses`（产品同款两步），但**不**经过
  文件监听、防抖窗口与 `InitFix` 补丁链：本批次不新增字段，因此不涉及实例修补。
- `MAX_ANON_PER_HOST = 128` 是夹具上界（实测 300 个匿名类的宿主被整体拒绝）。
- 多轮场景中"跑着新文本"的读数恒为 0：同形匿名类改体后在该族里一律被拒，多轮只证明了**身份**在多轮
  重排下的正确性，没有证明多轮下的新体生效。
