# IF-X06-BATCH 实测记录 · 多宿主批级实例收集（8/16/32 宿主同批 + 批级并发创建）

> **文档类型**：实测记录（只登记读数与口径；实现状态以 [`docs/status.md`](../status.md) 为准）

本文件登记探针 `tests/adversarial/initfix-batch` 的口径与读数。怎么跑、控制项如何具备杀伤力见
[`../../tests/adversarial/initfix-batch/README.md`](../../tests/adversarial/initfix-batch/README.md)；
被审机制的规格见 [`../initfix/05-jvmti-heap.md`](../initfix/05-jvmti-heap.md)。

## 1. 走了哪个批级入口，凭什么说它是批级分支

调用的是 `remold.util.LibTool#getInstancesBatch(Class[], long[])`（带回传 native 分段耗时的诊断重载）。
它是批级入口的依据不是方法名，而是三件可测事实：

| 事实 | 读数手段 | 期望 |
|:--|:--|:--|
| native 批次符号存在 | `LibTool.batchScanIsNative()` | `true`（否则整轮判 `INCONCLUSIVE`，因为缺符号会静默退回逐类路径） |
| 一次批次 = 一次全堆遍历 | `LibTool.heapWalkCount()`（native 计数，非估算） | 8/16 个 target = **1** 次；32 个 = **2** 次（`BATCH_TARGET_LIMIT = 16`，`ceil(K/16)`） |
| 遍历真的发生 | `timings[1]`（`iterate` 段） | `> 0` ns |
| 逐类路径长什么样 | `unbatched-control` 场景主动跑 `getInstances` 循环 | 8 个 target = **8** 次 |

最后一行是关键对照：如果哪天 `getInstancesBatch` 退化成逐类循环（或 native 符号缺失），前两行的 1/2 会变成
8/32 并直接判红，而不会"看起来还是绿的"。

实测（`bash tests/adversarial/initfix-batch/run.sh --strict`，exit 0，28 行）：

| 场景 | 宿主数 | 实测遍历 | 期望遍历 | 实例总数 | missing | duplicate | foreign | 判定 |
|:--|--:|--:|--:|--:|--:|--:|--:|:--|
| static-8 | 8 | 1 | 1 | 31 / 34 / 32 | 0 | 0 | 0 | 绿（3 seed） |
| static-16 | 16 | 1 | 1 | 56 / 57 / 58 | 0 | 0 | 0 | 绿（3 seed） |
| static-32 | 32 | 2 | 2 | 105 / 107 / 104 | 0 | 0 | 0 | 绿（3 seed） |
| zero-host | 8（每第 3 个零实例） | 1 | 1 | 13 | 0 | 0 | 0 | 绿（3 seed） |
| unrelated | 8（另有 12 个同类形状无关实例） | 1 | 1 | — | 0 | 0 | 0 | 绿（3 seed），`leaked=0` |
| dual-loader | 2（同名类、两个 loader） | 1 | 1 | 11 | 0 | 0 | 0 | 绿（3 seed），`crossLoaderPlacements=0` |
| concurrent-8 | 8 | 1 | 1 | 32 存量 + 数千动态 | 0 | 0 | 0 | 绿（2 seed） |
| concurrent-32 | 32 | 2 | 2 | 128 存量 + 数千动态 | 0 | 0 | 0 | 绿（2 seed） |
| unbatched-control | 8 | 8 | 8（逐类） | 16 | 0 | 0 | 0 | 绿（3 seed） |
| no-scan-control | 8 | 0 | 0（不扫） | 24 | — | — | — | 绿（3 seed） |

（`static-*` 的实例总数随 seed 变化：每宿主 `1 + (h*7 + seed) % 5`，宿主 0 另加 10 个。宿主数量刻意不同，
否则"数量相同的两个槽位互换"会看起来仍然正确。）

## 2. Oracle 口径

- 预期集合只来自探针**自己建对象时**记的账本（强引用 + 宿主归属 + 业务 id），**不**从扫描结果反推。
- 判定只用**对象引用身份**（`==`）；`equals`/`hashCode`/`getClass()`/`toString` 一律不参与判定，
  每槽一个 `IdentityHashMap` 判重。
- 逐宿主对比 `expected / actual / missing / duplicate / foreign`，另加"同一对象不得被两个宿主槽位同时
  报出"（`sharedBetweenSlots`）。
- 实例自带的业务字段（`kind` + `id`）只用于诊断与对照项，不用于判定。

## 3. 批级并发创建：能声称什么

| 声称 | 是否可判 | 实测 |
|:--|:--|:--|
| 扫描**开始前**已发布的实例必须全部被收集、且各恰好一次（迁移承诺） | 可判，已断言 | `missing=0 / duplicate=0`（8 与 32 宿主两档、各两个 seed） |
| 扫描**期间**创建的实例：若被返回，必须是账本内的对象、不得重复、不得跨宿主 | 可判，已断言 | `foreign=0 / duplicate=0 / shared=0` |
| 扫描期间创建的实例**必须**出现在同一轮结果里 | **不判**，也不该判 | 一次单遍堆遍历是否路过"刚分配在这片区域"的对象是遍历属性，不是分类属性；探针把它计成 `collectedFromDuringScanCohort` 读数而不是断言 |

静态批级收集与批级并发创建是**两套独立行、两套独立判据**，一行绿不会掩盖另一行红。

## 4. 变异（两条单点击杀）

产品实现不在本批写域内（`battle_mutation` 拒改 `tests/`），因此把两种"扫描结果错了"的形态注入在探针与产品
的唯一接触点（批级结果），断言必须分别变红：

| 变异 | 注入内容 | 期望红在哪 | 实测 |
|:--|:--|:--|:--|
| M1 | 从某个宿主槽位里丢掉一个已收集对象 | `missing` 断言 | `FAIL`，`missing=1 of 11` |
| M2 | 把某个已收集对象再塞一份进同一槽位 | `duplicate` 断言 | `FAIL`，`duplicate=1` |

两次注入后源码按原字节恢复（脚本内置 `sha256` 校验），`killed=2 survived=0`。

## 5. 未覆盖（口径边界）

- `hasLiveInstancesBatch`（存在性探测，`BATCH_LIVENESS_TARGET_LIMIT = 1024`）是另一个入口、另一套语义
  （不物化快照），本载体不判它。
- 子类与父类**同时**作为 target 的多态语义（同一对象出现在两个槽位）：批级契约明确允许，本载体的 target
  全是互不相关的叶子类，因此并集掩码那条路径没有被覆盖。
- 数组类、hidden class、lambda 作为 target；多个 chunk 边界**各自**与并发叠加；`MAX_ANON_PER_HOST` 量级的
  同批类数。
- 快照之后 InitFix 做什么（Stage A/B/C 与补丁写入）：本载体判的是"收集这一步"，不是"补丁是否落到实例"。
