# IF-X11 实测记录 · `PENDING` 弱键生命周期

> **文档类型**：实测记录（只登记读数与口径；实现状态以 [`docs/status.md`](../status.md) 为准）

> 载体为 `tests/adversarial/pending-lifecycle`（`run.sh --strict`）。本文件不登记实现状态：机制状态与残余风险
> 见 [`docs/status.md`](../status.md)（含风险 38）。
> 生产代码在本轮**未改动**：发现的一处语义缺口只做观测与最小修复建议（§5）。

## 1. 入口与被测对象

| 项 | 值 |
|:--|:--|
| 载体 | `tests/adversarial/pending-lifecycle/run.sh --strict`（10 行，每行一个独立子 JVM） |
| 被测表 | `InitFix.PENDING = synchronizedMap(WeakHashMap<Class<?>, PendingPatch>)` |
| 注册路径 | 真实 `InitFix.transform(host, newBytes, ClassDiffUtil.diff(v1, v2))`——夹具用真实 javac 编译 v1/v2，宿主由一次性 `URLClassLoader` 从**新**字节码加载（生产形态） |
| 清理入口 | 惰性：`InitFix.transformNow` 开头调用 `cleanupStalePatches()`；诊断入口 `InitFix.sweepStalePatches()` 立即跑一次。**没有后台定时器** |
| TTL | 默认 `PENDING_TTL_NANOS = 5min`，`setPendingTtlNanos` 覆盖，每行 `finally` 恢复 |
| 收集观测 | `WeakReference` + `ReferenceQueue` + GC 压力循环 + 有界等待（默认 30s，`-Dpending.gcBudgetMs`）；单次 `System.gc()` 不构成通过 |

## 2. 值对象图审计（`PendingPatch` 是否间接钉住宿主）

`PendingPatch(PatchPlan plan, byte[] bytes, long createdNanos, boolean twoPhase, Map<String,String> replayOwners)`
逐分支过一遍：

| 引用路径 | 持有什么 | 能否回到宿主 `Class`/`ClassLoader` |
|:--|:--|:--|
| `plan.instanceTasks/staticTasks[].methodName/fieldName/batchMethodName` | `String` | 否 |
| `...dependencies` / `...batchDependencies` | `Set<String>` / `Set<InitFixBatchGraph.FieldKey>`（`FieldKey` 两个 `String`） | 否 |
| `FieldPatchTask.constantInit.value`（`Object`） | 由 `InitFixPatchEmitter.decodeConstantInitSpec` → `decodeConstantPush` 产出：装箱基本类型 / `String` / `null`，其余一律 `UNSUPPORTED_CONST` 被拒 | 否 |
| `plan.applyFields.values()` → `ReplayField.expected/bootstrapArgument/newRaw`（三个 `Object`） | `expected`/两端 `natural()` 只返回装箱基本类型；`bootstrapArgument/newRaw` 来自 `LdcInsnNode.cst`（`Integer/Float/Long/Double/String`，或 ASM `Type`/`Handle`——只持**描述符字符串**） | 否 |
| `plan.valueReplayTasks[]` | 字段名 + 描述符 + 指纹字符串 | 否 |
| `plan.fusedBatchGroups[]` | `String` + `int[]` | 否 |
| `bytes` / `replayOwners` | `byte[]` / `Map<String,String>` | 否 |

运行时复核（`indirect-graph` 行）：

```
graph.classEdges       = none
graph.loaderEdges      = none
graph.hostInstanceEdges = none
graph.nodesVisited     ≈ 100（深度 ≤ 8，只跟实例字段，不跟 static 字段）
```

静态走查的边界写在这里：`RemoldAgent` 自己的 `bytecodeCache` 等按宿主命名的缓存**不在** `PendingPatch` 里；
本行只回答"`PENDING` 的 value 侧有没有回到 key 的强引用链"，不回答"还有没有别的机制钉住宿主"。

## 3. 两条回收机制分开验的读数

| 行 | 场景 | 关键读数 |
|:--|:--|:--|
| `indirect-graph` | 登记后释放测试侧全部强引用 | `gc.enqueuedWithinBudget=true`，`gc.waitedMs=35`，`hostCollected=true`，`loaderCollected=true` |
| `weakkey-map-cleanup` | 弱键被清后的表状态 | `cleanup.sizeAfterCollection=0`；见证宿主 `cleanup.witnessDebt=[label]`（仅它自己那一个字段） |
| `dual-loader` | 两个 Loader 加载同名类，释放其一 | `dual.pendingAfter=1`（存活者仍在）、`gc.waitedMs=28`、`dual.ledgerSurvivor=[label]` |
| `ttl-expired` | 宿主存活 + TTL 过期 | `ttl.pendingBefore=1` → `pendingAfter=0`；`ledgerAfter=[label]`；`reason=pending patch expired before apply (age=0s)` |
| `ttl-live-control` | 默认 TTL 下清扫 | `pendingAfterSweep=1`、`ledgerAfterSweep=[]`；改成 0 后 `pendingAfterExpiry=0`、`ledgerAfterExpiry=[label]` |
| `redefine-failed` | `afterRedefineFailed` | `failed.elapsedMs=0`（不等待 TTL）、`ledger=[label]`、`reason=redefine failed; patch never applied`、二次调用台账不变、`fieldAfterApplyAttempt=null` |
| `concurrent-terminal` | 4 清扫 + 4 失败 + 1 丢弃并发 | `race.elapsedMs` 数十毫秒、全部线程在预算内结束、`race.pendingAfter=0`、`race.ledger=[label]`、原因为单一终态 |
| `no-registration-control` | 去触发 | `pending=0`、`ledger=[]`、清扫后不变 |
| `unrelated-loader-control` | 无关同类操作 | 本宿主 `ledger=[label]`、无关类 `ledger=[]` |

**口径**：A 类卸载路径下"已卸载宿主不该有 `FieldLedger` 欠账"——台账本身是弱键，条目随类消失；因此该行的判据
是"见证宿主只被记了自己的那一个字段"（若清扫把已卸载宿主的字段记到任何存活键上，见证宿主会多出一项）。

## 4. 变异检查

`battle_mutation` 拒改 `tests/`，故用载体脚本在探针与产品唯一的接触点注入，跑完按 sha256 还原
（`tests/adversarial/pending-lifecycle/mutation-check.sh`）：

| 变异 | 注入内容 | 变红行 | 变红断言 |
|:--|:--|:--|:--|
| M1 | TTL 过期只摘条目不记账（"到期不记账"） | `ttl-expired` | `the unwritten field is booked in FieldLedger (debt=[])`；`the booking says why (reason=)` |
| M2 | 清扫忽略 TTL，把还活着的补丁丢掉（"提前清理"） | `ttl-live-control` | `with the default TTL nothing is swept`；`and only then is the debt booked` |

读数：`mutation-check: killed=2 survived=0`。

## 5. 语义缺口：修复前观测与修复后读数（风险 38，`114fb38` 已修）

**同一 `Class` 再次注册补丁时，被替代补丁的未补字段欠账被静默丢弃。**

这是**产品缺陷观察**，不是"按设计如此"：同族另三条终止路径都会记账，唯独这一条漏；`core/` 在本批未改动。

- 读数：`re-registration` 行 → `firstLedger=[]` → `secondPatchGenerated=true` → `patchReplaced=true` →
  `ledgerAfterSecondRegistration=[]`。`label` 既没被写过，也不在下一轮 Diff 里（它已经存在于类中），
  台账里也没有——永久遗忘。
- 成因（读码，未改）：`InitFix.transformNow` 开头 `PENDING.remove(host)` 直接丢弃旧补丁，随后按**当前**类的
  diff 重新规划；另外三条终止路径（`cleanupStalePatches` / `InitFixRuntimeDriver.afterRedefineFailed` /
  `discardPending`）都会把非 `replay` 任务写进台账，唯独这一条不写。
- 最小修复方案：在 `transformNow` 的 `PENDING.remove(host)` 处保留被摘除的补丁，对
  `plan().allTasks()` 中 `replay() == false` 的字段执行
  `ledgerPutIfAbsent(host, task.fieldName(), "previous pending patch replaced before apply")`，
  与 `afterRedefineFailed` 逐条对齐；不需要给 `PendingPatch` 加字段。
- **修复后读数**：`re-registration` 转绿（`ledgerAfterSecondRegistration` 为空是正确结果——台账并集当场把
  `label` 重新纳入新补丁计划，判据改为"新计划 ∪ 台账"仍被跟踪）；新增 `supersede-multifield` / `supersede-chain` /
  `supersede-reason-precedence` / `supersede-not-applied` / `supersede-race` 五行；变异 revert 实现后 `--strict` 变红。
- 修复前该行在载体里声明为 **red**（`MODES` 表），`--strict` 要求"实际=声明"：修好后必须把声明改成 green，
  否则门禁会以"声明过期"报红。

## 6. 未覆盖

- `hasLiveInstancesBatch`、`InstanceTracker`、`applyPatch` 在真实实例上的写入终局（属 IF-X06 / IF-X06-BATCH）。
- `reinitApplied` / `valueReplayApplied` / `replayOwners` 的清理只经台账间接观测；`@RemoldReinit` 与 L1 通道需
  `remold.agent.init_drift.*` 属性，未纳入本载体。
- 弱键被清与写台账之间的竞态（`host == null` 分支）不可确定性构造，只由见证宿主间接覆盖。
- `RemoldAgent.bytecodeCache` 等 `PendingPatch` 之外的按宿主缓存是否钉住宿主：未测。
