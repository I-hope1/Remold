# IF-X06：堆扫描窗口内并发建实例

> **文档类型**：实测记录（只写读数与判据口径；机制状态与残余风险以 [`docs/status.md`](../../../docs/status.md) 为准）

回答一个问题：**业务线程在 Stage A → 堆扫描 → Stage B → Stage C 的整个窗口里持续构造并发布对象时，InitFix 会不会静默漏修"已发布且已承诺迁移"的实例？**

```
bash tests/adversarial/initfix-heap/run.sh              # 全部场景
bash tests/adversarial/initfix-heap/run.sh --strict      # CI 口径：声明状态必须成立，硬判据不得破
bash tests/adversarial/initfix-heap/run.sh --strict --only heap-window --threads 32
REBUILD=1 bash tests/adversarial/initfix-heap/run.sh --strict   # 强制重建 agent jar（变异检查必须带）
SEED=424242 bash tests/adversarial/initfix-heap/run.sh --strict # 固定线程抖动序列
```

一个场景一个真实 JBR 子进程（`-javaagent` 两阶段路径）。判定只读**对象本身**：新增字段的值、构造期写入的初始化数据（`payload`/`id`）、以及 Stage C 之后新方法体的返回值；不使用 Remold 的报告文本、日志或内部计数当判据。

## 0. 契约声明（先如实记录，再按契约断言）

用户的提醒是对的：**不能简单要求"整个窗口内任何线程都看不到默认值"**——`StageASkeletonTest` 已经明确覆盖"新实例在注入前保持默认值"这一形态。Remold 既有可见性契约如下，逐条带依据：

1. **读者不被暂停**：窗口内业务线程照常分配、照常读取；Remold 不阻塞业务线程（`TwoPhaseCoordinator` 阶段 B 只对存活实例做条件 CAS，`docs/initfix/03-runtime-driver.md` §2）。
2. **窗口内新建实例由新构造器初始化**：阶段 A 保留**新**构造器/`<clinit>`（`StageASkeleton.buildWithLiveConstructors`，`core/src/remold/TwoPhaseCoordinator.java:176`），因此阶段 A→C 之间 `new` 出来的实例构造完成时新增字段已是新初值，不存在"半初始化实例"被发布。依据用例：`StageASkeletonTest#liveConstructorVariantInitialisesInstancesCreatedInTheWindow`（断言窗口实例 `b == 42`，并断言惰性变体为对照 `b == 0`）。
3. **窗口内旧方法体读不到新字段**：同一用例同时断言 `hi()` 仍返回旧体结果（`"v1:1"`）——即"新字段可见性"以 **Stage C 提交**为新旧方法体分界，而不是以 Stage A 为界。本文档与探针**不**声称"Stage C 之前新方法体就能读到新值"。
4. **枚举点在重定义生效之后**：`InitFix.beginBatchInstanceCollection` 由 `TwoPhaseCoordinator` 在阶段 A 生效之后、阶段 B 补丁之前调用（`TwoPhaseCoordinator.java:252`；`InitFixRuntimeDriver.beginBatchInstanceCollection` 注释与 `docs/initfix/05-jvmti-heap.md` §「批次实例收集」），因此"枚举完成 → 重定义生效"这条缝隙不存在（`docs/status.md` 风险 6）。
5. **终局边界（本探针的硬判据）**：**进入 Stage C 之后**，所有已发布实例都必须读到新初值——旧布局实例走补丁、窗口内实例走新构造器；并且初始化数据（`payload`/`id`）必须完好，不允许出现半初始化对象。

对应到本探针的判据：契约第 2/3 条由"迟到实例归属按构造阶段区分"实现；第 5 条是唯一硬终局；**没有任何判据要求"窗口内读不到默认值"**。

附带两条本批实测出来的机制事实（写清楚，避免下次又踩）：

- **新增字段的构造器赋值会被补丁重放**：`origin = "ctor-" + id` 这种确定性表达式，Remold 会逐实例求值后写到存量实例上（读数 `originReplayedByPatch = published`，即所有存量实例都读到了 `"ctor-<id>"`）。因此"字段值"**不能**用来区分"补丁写的"还是"新构造器写的"。
- **非确定初值会被整类拒绝**：把同一表达式换成 `System.nanoTime()` 后，产品直接 `INITFIX-REFUSE ... new field initializer cannot be extracted`（`INITFIX-UNEXPRESSIBLE-INIT`），该类不进本批、不重定义。这属于既有的 fail-closed 行为，不是本批缺陷。

## 1. 场景与声明状态

| 场景 | 线程 | 声明状态 | 说明 |
|:--|:--|:--|:--|
| `heap-window` | 8 / 32 | `MIGRATED` | 主场景：四个创建阶段的已发布实例全部读到新初值，无一静默漏修 |
| `heap-no-trigger` | 8 | `NO-PATCH` | 对照①（去触发）：不触发任何重定义，什么都不得被迁移；若这里读出 7，主判据就没有判定力 |
| `heap-bystander` | 8 | `BOUNDED` | 对照②（换无关输入）：同形态但改的是无关类，目标类必须纹丝不动、无关类必须被迁移 |
| `selfcheck-unknown-mode` | — | `INCONCLUSIVE` | 未知模式必须 exit 2，禁止回落成任何真实场景 |
| `selfcheck-thread-bounds` | — | `INCONCLUSIVE` | 线程数不在 8~32 必须 exit 2（不是"跑个更小的实验"） |

## 2. 阶段划分与终局判据

每个实例在**构造完成、发布进队列的那一刻**打上阶段标签（标签来自探针自身观测，不来自日志）：

| 阶段 | 定义 | 构造者 | 期望 |
|:--|:--|:--|:--|
| `PRE_A` | 触发重定义之前发布 | 旧构造器 | 必须被补丁迁移到新初值 |
| `A_BEFORE_SHAPE` | 已触发、但新结构尚未出现在活类上（扫描窗口队列） | 旧构造器 | 必须被枚举到并迁移 |
| `A_AFTER_SHAPE` | 新结构已出现、Stage C 未提交 | 新构造器 | 构造完成即为新初值 |
| `POST_C` | Stage C 已提交 | 新构造器 | 新初值 + 新方法体可见 |

"新结构已出现"的观测手段：读**活类**（`instance.getClass()`）是否声明了新字段——结构重定义会发布新的 `Class` 对象，缓存旧 `Class` 的探针看不到新字段（这也是早期一版误判 `never visible` 的原因）。

硬判据（`--strict` 下任一为 false 即红）：

- `window-preAInstancesExist` / `window-scanWindowInstancesExist` / `window-postCInstancesExist` / `window-postShapeCohortOrBlockedInNew`：**四段覆盖非空**（否则场景是空转）；最后一条允许"窗口内确实没有新发布"的唯一替代证据是"停表时仍有线程停在 `new` 里"（`inFlightAtStop > 0`），后者也不会出现时判红。
- `window-noSilentlyMissedPromisedInstance`：`PRE_A` + `A_BEFORE_SHAPE` 里**一个都不许**停在新初值之外。
- `window-noLateInstanceAtDefault`：`A_AFTER_SHAPE` + `POST_C` 也不许停在默认值（阶段 A 保留新构造器，迟到实例应当出生即正确）。
- `window-payloadIntact`：`id` 与 `payload` 必须自洽，抓半初始化对象。
- `window-newBodySeesNewValue`：Stage C 之后 `stamp()`（新方法体，读新字段）必须返回新初值——业务终局。

## 3. 读数（JBR 21.0.8，seed 20261130，单轮）

| 场景 | published | PRE_A | A_BEFORE_SHAPE | A_AFTER_SHAPE | POST_C | 漏修 | 状态 |
|:--|--:|--:|--:|--:|--:|--:|:--|
| `heap-window-8` | 12984 | 768 | 9934 | 788 | 1494 | 0 | MIGRATED |
| `heap-window-32` | 56160 | 3134 | 43256 | 4034 | 5736 | 0 | MIGRATED |
| `heap-no-trigger-8` | 16079 | 16079 | 0 | 0 | 0 | 未迁移（如预期） | NO-PATCH |
| `heap-bystander-8` | 13390 | 765 | 10782 | 340 | 1503 | 目标类未迁移（如预期） | BOUNDED |

每格读数为"该阶段发布数 / 其中读到新初值数"（本表两列相等，故只列发布数）。`heap-bystander-8` 的 `bystander.targetDeclaresNewField = false`，即目标类连新字段都没有被加上——无关输入确实被隔离。

**扫描窗口覆盖证据**：`A_BEFORE_SHAPE` 是"触发之后、阶段 A 生效之前"发布的实例，它们只能被 Stage B 之前的枚举找到。8 线程 9934 条、32 线程 43256 条，**全部被迁移**（`atNewValue` 与 `total` 相等），这就是"JVMTI 堆扫描覆盖窗口内新建实例"的直接读数；`PRE_A` 段同理。`A_AFTER_SHAPE` 段的存在（788 / 4034）则证明窗口内确实有新实例被创建，而它们由新构造器初始化、无需补丁。

**边界（如实记录）**：本场景只有 1 个宿主类，低于 `InitFix.BATCH_HEAP_SCAN_MIN_TARGETS = 8`，因此走的是**逐类实时枚举**路径（`applyPatch` 内的 `getInstances`），批次级 `getInstancesBatch`（`IterateThroughHeap` 一次填 K 个 target）未被本探针覆盖；批次路径需要 ≥8 个宿主同时重定义，属于另一条通道（`BatchScanReportEquivalenceTest` 覆盖其与逐类路径的等价性）。

## 4. 负对照与变异检查

- **去触发对照** `heap-no-trigger`：不写新源码，`atNewValue` 全 0 ⇒ 主判据"读到 7"确实由重定义因果产生。
- **换无关输入对照** `heap-bystander`：只重定义无关类，目标类 `atNewValue` 全 0 而无关类被迁移。
- **变异（battle_mutation，`strategy:logic`，被测实现）**：把 `TwoPhaseCoordinator` 的阶段 A 骨架从 `StageASkeleton.buildWithLiveConstructors` 换成 `StageASkeleton.build`（惰性变体，旧构造器）⇒ `heap-window-8` 由 `MIGRATED` 变 `MISSED`（exit 3），击杀判据为 **`window-noLateInstanceAtDefault`**。同一日志里基线为 `MIGRATED rc=0`、变异后为 `MISSED rc=3`，恢复原字节后再次为绿。

## 5. 复现与确定性

- `SEED` 只固定每个线程的抖动序列，**不固定发布条数**：条数由调度决定（同 seed 两跑 12948 / 12929）。可复现的是**判定与四段覆盖**（两跑均 `MIGRATED`、四段均非空），不是计数。
- 所有等待都有界（`deadlineMs` 默认 30s）：等不到"新结构可见"或"Stage C 提交"一律 `INCONCLUSIVE`，绝不按 PASS 处理。
- 若发现已承诺实例被漏修，探针给 `MISSED`（exit 3）并打印最多 5 条样本（`OBS heapscan.missedPromised`），不打印对象地址等不可复现信息。

## 6. 产物

`results/summary.tsv`（首行表头 `mode/state/exit/secs/hs_err/seed`）、`results/criteria/<场景>.tsv`（`<名字>\t<true|false>\t<hard>`）、`results/logs/<场景>.log`（`OBS heapscan.*` + `HEAPSCAN-VERDICT`）、`results/logs/<场景>.hs_err`（有则判 `VM_FATAL`）。`results/` 已 gitignore。
