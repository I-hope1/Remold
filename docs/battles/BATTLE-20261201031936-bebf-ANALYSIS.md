# 战报 · 战役 battle-20261201031936-bebf

> **文档类型**：审计记录（战役实证战报；全局实现状态以 [docs/status.md](../status.md) 为准）

> 生成时间 2026-12-01T03:46:12.151Z · 阶段 reported-gaps · 基线 feat/initfix-batch-scan@f4203a659a0e · 证据 6 条（已作废 0）

## 1. 目标
验证 Remold 的批级实例收集路径（真实 getInstancesBatch / IterateThroughHeap，不得用循环调用单宿主 getInstances 模拟）在 8/16/32 个宿主同批时完整、准确、无跨宿主混淆：每宿主建不同数量的唯一 ID 实例、测试侧另存强引用与宿主归属、用对象引用身份（非 equals）验证每个预期实例恰好出现一次、无遗漏无重复无错归属、零实例宿主不污染他人、无关类不混入、多 ClassLoader 同名 Class 不混淆；并单独验证批级扫描期间并发创建（与静态批级收集分开判定，一个失败原因一个测试）；Oracle 不得从被测批量扫描结果反推预期集合；不修生产扫描算法（除非测试证明确有缺陷，则只提最小修复方案）、不降低现有单宿主 IF-X06 断言。

## 2. 批次结果
| 批次 | 标题 | 耦合 | 状态 | 提交数 | 探针(通过/终态) | 红基线 | 变异(击杀/总) | 合流 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| IB | IF-X06-BATCH：多宿主批级实例收集（8/16/32 宿主同批，真实 getInstancesBatch/IterateThroughHeap）+ 批级并发创建，引用身份 Oracle | high | merged | 2 | 3/3 | 0 | 0/0 | ✓ |

### 2.1 台账口径
- **终态探针**：`expect_exit=0` 的活跃探针，计入 `通过/终态` 分母；同一 batch+label 只有最后一条是终态。
- **红基线**：`expect_exit≠0`，只证明“期望失败确实发生”（TDD 红基线），单独计数，**不进终态分母**。
- **已作废**：`battle_invalidate` 排除；**SUPERSEDED**：被同 batch+label 的后续证据覆盖，均不计入终态。

### 2.2 结构变更摘要（git diff --numstat，客观事实）
| 批次 | 文件 | +/- | 标记 |
| --- | --- | --- | --- |
| IB | docs/adversarial/06-if-x06-batch-multi-host-scan.md | +81 / -0 |  |
| IB | tests/adversarial/initfix-batch/.gitignore | +2 / -0 | ⚠ 测试/构建/CI |
| IB | tests/adversarial/initfix-batch/README.md | +103 / -0 | ⚠ 测试/构建/CI |
| IB | tests/adversarial/initfix-batch/mutation-check.sh | +108 / -0 | ⚠ 测试/构建/CI |
| IB | tests/adversarial/initfix-batch/run.sh | +188 / -0 | ⚠ 测试/构建/CI |
| IB | tests/adversarial/initfix-batch/src/batchscan/BatchScanProbe.java | +695 / -0 | ⚠ 测试/构建/CI |

> ⚠ 有 5 个测试/构建/CI 相关文件被改动：主指挥官应追问是否削弱了断言或门禁（diffStat 只陈述事实，不做裁决）。

## 3. 不变量证据矩阵
| 不变量 | 声明 | 覆盖证据 |
| --- | --- | --- |
| C1 | 必须真跑批级入口（getInstancesBatch/IterateThroughHeap）；用循环调单宿主 getInstances 冒充批级视为无效 | 202612010336, 202612010337, 202612010341, 202612010345 |
| C2 | Oracle 独立于被测：预期实例集合由测试侧自己建对象时记录，不得从扫描结果反推；身份用对象引用（==），不得用 equals/hashCode/类名 | 202612010336, 202612010337, 202612010341, 202612010345 |
| C3 | 逐宿主对比期望数/实际数/差集，无遗漏、无重复、无跨宿主错归属；零实例宿主与无关类不得污染 | 202612010336, 202612010337, 202612010341, 202612010345 |
| C4 | 固定种子、独立 JVM、真实 JBR、有界等待、失败现场日志与真实退出码；静态批级收集与批级并发创建分开判定 | 202612010336, 202612010341, 202612010345 |

### 3.1 变异语义锚点（变异点 → 变红用例 → 不变量）
| 批次 | 变异点 | 变红用例 | 不变量 |
| --- | --- | --- | --- |
| - | 无有效击杀变异 | - | - |

## 4. 实证台账（压缩）
- [ev-20261201033649-773e] probe 批次 IB · exit 0 · SUPERSEDED · stdout fb986a1c7a21 · SUPERSEDED（被 ev-20261201034108-71fa 覆盖）
- [ev-20261201033709-7dca] probe 批次 IB · exit 0 · PASS · stdout b6075feb6207
- [ev-20261201034108-71fa] probe 批次 IB · exit 0 · PASS · stdout e73535372c82
- [mrg-20261201034250-db1a] merge 批次 IB · OK · 23076b2
- [ev-20261201034450-7c42] probe 批次 IB · exit 0 · PASS · stdout cfe6c699d897
- [ev-20261201034549-3ad0] probe 批次 - · exit 0 · PASS · stdout 707a7add36bf

## 5. 机械缺口与风险 (0)
- 无

## 5.1 已接受局限 / 挂账债务 (8)
- **批级入口是」测出来的、不是声明的「（本批最关键的设计）**：走 `LibTool.getInstancesBatch(Class[], long[])` → `nGetInstancesBatch` → 每 16 target 一个 chunk 一次 `IterateThroughHeap`。探针用 `batchScanIsNative()=true`（否则整轮 INCONCLUSIVE）+ **native 真实遍历计数** `heapWalkCount()` 断言：8 target = 1 次、16 target = 1 次、32 target = **2** 次（`ceil(K/16)`）、`timings[1]>0`；同时 `unbatched-control` 主动跑 `getInstances` 循环断言 **8** 次。**native 符号缺失时 `getInstancesBatch` 会静默退回逐类路径——那正是」看起来有覆盖「的陷阱**，所以两条读数必须对得上，任何退化当场判红。
- **三档静态（3 seed，28 行全绿）**：`static-8/16/32` → 宿主 8/16/32、遍历 1/1/2、实例 31–34 / 56–58 / 104–107，**missing=0 / duplicate=0 / foreign=0 / shared=0**；各宿主**实例数刻意不同**并逐条列出 expected≠actual，专门堵」同数量槽位互换仍正确「这种假绿。身份判定用对象引用 `==`（非 equals/类名），预期集合由测试侧建对象时自己的账本给出。
- **批级并发（与静态分开判）**：`concurrent-8/32` × 2 seed，`publishedTotal` 数千到 11 万；**存量 cohort missing=0、duplicate=0、foreign=0、shared=0**。**没有**断言」扫描期间创建的对象必须出现在同一轮结果「——单遍堆遍历是否路过刚分配对象是遍历属性、不是分类属性，写成断言只会得到一条随机红的规则；只记 `collectedFromDuringScanCohort` 读数。代价是这一档对」漏掉中途发布的对象「不敏感，已写进未覆盖清单。
- **四组对照各有牙齿**：`zero-host`（每第 3 个宿主 0 实例）证明空槽不污染；`unrelated`（8 个同类形状无关实例）`leaked=0`；`dual-loader`（同名类两个 loader）`crossLoaderPlacements=0`；`no-scan-control`（0 次遍历）。
- **变异 2/2 击杀**（sha256 还原）：M1 让批级结果丢一个对象 → 红在 `missing=1 of 11`；M2 把同一对象塞两份 → 红在 `duplicate=1`。即」遗漏「与」重复「两个失败原因都被这套测试真实打过。
- **一处必须记的自查**：第一版 `concurrent-*` 用普通 `ArrayList` 记账本，创建线程会在主线程遍历时抛 `ConcurrentModificationException`，表现为」随机 rc=1 且无任何 OBS「——**这类失败看起来像产品崩了，实际是探针自己的 bug**。改成快照读 + `IdentityHashMap` 后 4×2 次重复运行全稳定。
- **未覆盖（如实登记）**：`hasLiveInstancesBatch`（1024 上限，另一入口/另一语义）、子类+父类同批的并集掩码多态、数组/hidden/lambda target、多 chunk 边界各自叠加并发、快照之后 InitFix 的 Stage A/B/C 落盘。
- **风险**：`concurrent-32` 在 2 核机器上耗时波动大（单行 6~18s、整轮曾到 198s）；报告未做耗时结论（无同轮次分布支撑）。**本批未改生产代码，未发现产品缺陷**，故无需最小修复方案。

## 6. 下一步
- 可执行 battle_audit 复核；通过后 battle_seal 结案。
