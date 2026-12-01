# 变异红图谱：一次临时变异 → 哪些 JUnit 用例变红（T10 之后的第一张红图谱）

> **文档类型**：实测记录（读数按轮次与命令记录，不跨轮次拼接；实现状态以 [`docs/status.md`](../status.md) 为准）
>
> 目的：把"一个测试对应一个独立失败原因"这条原则变成可核对的数据——对 `core/` 的 13 个检查点各做**一次**
> 临时行为变异，跑完整 `:tests:test`，记录**哪些用例真的变红**。只出报告与可重跑载体，本轮**没有删除、
> 没有修改任何测试**，`core/` 也没有留下任何改动（每次变异前 `git diff` 为空，变异后 `git checkout` 还原并
> 再次断言为空）。

## 1. 方法与判据

- 载体：[`tests/adversarial/mutation-redmap/`](../../tests/adversarial/mutation-redmap/)（`mutations.tsv` 是数据表，
  `run.sh` 是驱动器，`mutate.py`/`collect.py`/`analyze.py` 分别负责逐字节改写、读 XML、出汇总）。
- 命令：`bash tests/adversarial/mutation-redmap/run.sh`（串行，`--no-daemon`，每条 `RUN_TIMEOUT=900s`）。
- **红的判据**：`tests/build/test-results/test/*.xml` 里带 `<failure>`/`<error>` 的 `<testcase>`（结构化数据），
  不 grep 控制台；每轮跑前清空该目录，避免上一轮残留 XML 冒充本轮结果。
- 每轮记录：`> Task :tests:test` 是否 `EXECUTED`（U-TO-DATE / FROM-CACHE 记 `NOT-RERUN`，不算击杀）、构建退出码、
  本轮执行用例总数、耗时。构建失败但无失败用例 → 记 `INCONCLUSIVE`，**不**记 survived。
- 环境：Linux aarch64 / 2 核 / temurin 21.0.13；基线一轮 `:tests:test` = **1527 用例 / 0 失败 / 3m58s**；
  每条变异一轮 = **149–157 s**（串行 13 轮，无并发重任务）。

## 2. 红图谱（13 条变异）

| # | 变异点（文件 · 机制） | 变红用例（`类#方法`） | 状态 |
|:--|:--|:--|:--|
| m01 | `BytecodeCodeCheck.decodeOne` · 指令流保留操作码 0xCA–0xFF 拒绝 | `BytecodeCodeCheckTest#reservedOpcodeInjectedIntoValidClassIsRejected()`、`#illegalOpcodePayloadIsRejected()`、`adversarial.RejectCorpusManifestTest#gateVerdictsMatchTheDeclaredExpectations()` | killed |
| m02 | `BytecodeCodeCheck.checkStackMapTable` · 条目数 vs `code_length` | `BytecodeCodeCheckTest#stackMapEntryCountBeyondCodeLengthIsRejected()`、`RejectCorpusManifestTest#gateVerdictsMatchTheDeclaredExpectations()` | killed |
| m03 | `RemoldAgent.majorSafetyProblem` · class major < 50 门 | `RedefineEntryGateTest#legacyClassMajorIsRejected()`、`RejectCorpusManifestTest#gateVerdictsMatchTheDeclaredExpectations()` | killed |
| m04 | `InitFixRuntimeDriver.isInitialized` · 未初始化守卫（不变量 1） | `RedteamRuntimeBytecodeRegressionTest#staticOnReloadIsNotInvokedOnAnUninitializedClass()`、`#initInFlightDistinguishesNeverInitializedFromRunningClinit()` | killed |
| m05 | `InitFix.PENDING` · 弱键（不变量 2） | 载体层（不在 `:tests:test` 内）：`tests/adversarial/pending-lifecycle` 的 `indirect-graph` / `weakkey-map-cleanup` / `dual-loader` 三行由 GREEN 转 INCONCLUSIVE | **survived**（有强信号，非"无差异"；见 §4） |
| m06 | `InitFixRuntimeDriver.isolatableLinkFailure` · LinkageError 窄判定（不变量 4） | — | **survived** |
| m07 | `InitFixRuntimeDriver.afterRedefineFailed` · 失败时弹出暂存补丁 + 记台账（不变量 5） | — | **survived** |
| m08 | `LayoutDecisionEngine` · 字段删除"批次外读者为空"才 WAIVE | `LayoutGateWiringTest#removedFieldWithOutOfBatchReaderIsRejected()`、`#staticFieldRemovalUsesTheSameReaderRule()`、`DynamicGateWiringTest#targetInBatchIsNotTreatedAsItsOwnReader()`、`DynamicLayoutWaiverTest#removedFieldWithAnOutOfBatchReaderIsStillRejected()`、`RemovedMemberScanIsolationTest#aRealReaderOfClassBStillRejectsIt()` | killed |
| m09 | `LayoutDecisionEngine` · 读者扫描未完成必须拒绝 | `LayoutGateWiringTest#unscannedStaticFieldRemovalIsRejected()`、`#unscannedRemovalFallsBackToLiveness()`、`BatchHotpathOptimizationTest#layoutDecisionEngineEvaluatesLivenessLazily()` | killed |
| m10 | `DebounceWindow.onClass` · 外部 latch 的"立即到期"不被后续事件延后 | `BuildTriggerTest#lateClassEventCannotPostponeLatchedDue()`、`DebounceWindowTest#markerDueIsStickyAcrossFollowingClassEvents()` | killed |
| m11 | `AnonHostResolver.groupHost` · 采用更长的已知宿主名 | — | **survived** |
| m12 | `vcs.VcsCommitGate.shouldCommit` · 有回滚的批次不得提交 | `VcsCommitGateTest#refusesRolledBackBatch()` | killed |
| m13 | `ClassDiffUtil.METHOD_HASH_CACHE` · 弱键缓存 | — | **survived** |

killed = **8**，survived = **5**，其余状态（`NOT-RERUN`/`INCONCLUSIVE`/`BUILD-FAIL`/`HANG`）= 0。

原始改写（每条 ≤2 行，完整 unified diff 在 `results/diffs/<id>.diff`）：

```text
m01  -  return "reserved opcode 0x" + Integer.toHexString(opcode) + " at offset " + pc;
     +  return null;
m02  -  return "StackMapTable declares " + entries + " entries for a " + codeLength + "-byte method";
     +  return null;
m03  -  if (payloadMajor < MIN_SAFE_CLASS_MAJOR) {
     +  if (payloadMajor < 0) {
m04  -  return !UNSAFE.shouldBeInitialized(clazz);
     +  return true;
m05  -   Collections.synchronizedMap(new WeakHashMap<>());        // PENDING
     +   Collections.synchronizedMap(new java.util.IdentityHashMap<>());
m06  -  return !(cause instanceof LinkageError);
     +  return true;
m07  -  PendingPatch dropped = PENDING.remove(clazz);             // afterRedefineFailed
     +  PendingPatch dropped = null;
m08  -  if (!scan.hasFindings()) {
     +  if (true) {
m09  -  if (res.verdict() == ...REMOVED_FIELD && !scan.scanned()
     +  if (res.verdict() == ...REMOVED_FIELD && false
m10  -  classDeadlineNanos = Math.min(classDeadlineNanos, nowNanos);
     +  classDeadlineNanos = nowNanos + classWindowNanos;
m11  -  if (knownNames.contains(parentOnly) && parentOnly.length() > id.host().length()) {
     +  if (false) {
m12  -  if (rolledBack != 0) return false;
     +  if (false) return false;
m13  -  Collections.synchronizedMap(new WeakHashMap<>());        // METHOD_HASH_CACHE
     +  Collections.synchronizedMap(new java.util.IdentityHashMap<>());
```

**确定性与重跑**：`m06-linkage-isolatable` 单独重跑一次（`--only`，150 s，1527 用例）仍是 `survived`、零变红
——survived 不是单次抖动。`run.sh --summary` 与 `audit.py`（逐行核对日志/失败清单/执行状态）都从落盘数据复算，
不依赖本次会话的内存状态。

## 3. 清单 (a)：共红簇（同一用例在 ≥2 个变异下一起红）

本轮只有一个跨变异共红簇：

| 用例 | 共红变异数 | 变异集合 |
|:--|--:|:--|
| `remold.adversarial.RejectCorpusManifestTest#gateVerdictsMatchTheDeclaredExpectations()` | 3 | m01、m02、m03 |

人判（**"共红"不等于"重复"**）：

- 这是唯一一条把"整张 46 条语料表的判定"一次断言的用例，所以任何入口门禁被破坏它都会红——它是**结构性共红**，
  不是同一失败原因的重复。
- 但它对 m01/m02/m03 这三个原因**没有独立信号**：三条变异各自都有专属单元用例（`BytecodeCodeCheckTest` ×2、
  `RedefineEntryGateTest`），因此语料表用例在这三个原因上是**冗余信号**；它能带走的唯一增量是"其余 42 条
  没有专属单元用例的语料条目"。
- 结论：**不建议删除**（删掉就丢掉 42 条覆盖）；如果要按"一测试一失败原因"瘦身，正确动作是把"语料表整体判定"
  拆成"门禁决策"（单元层已有）+ "语料字节与期望一致"（`RejectCorpusManifestTest` 的清单/摘要校验）两部分，
  而不是删表。本轮不动测试，只登记候选。

除该簇外，8 条 killed 变异里没有任何两条共享同一个变红用例——即当前 JUnit 层对入口门禁、布局门、防抖、
VCS 提交门的信号是**互斥**的。

## 4. 清单 (b)：survived 缺口（变异后无任何用例变红）

| 变异 | 机制 | 现在靠什么兜底 | 判定 |
|:--|:--|:--|:--|
| m05 | `PENDING` 弱键（不变量 2） | `:tests:test` 内仍无弱引用/GC 断言（`BatchHotpathOptimizationTest` 只断言"没有 pending 时不探测"）；`tests/adversarial/pending-lifecycle` 的 GC 行能**观测到**契约被破坏，但把"30000ms 内未回收"归为 `INCONCLUSIVE`（exit 3）而不是红——"被钉住"与"GC 没跑到"在外部不可区分，判红需要未经证实的假设 | **真缺口（`:tests:test` 口径）**；载体层为"检测到但未命名" |
| m06 | `isolatableLinkFailure`：`BootstrapMethodError` 的 cause 本身是 `LinkageError` 必须熔断 | 无：`UpdateRefLinkageGateTest` 测的是**另一个**函数（`UpdateRef.isHotSwapLinkageError`，更宽的分类），窄判定分支无断言 | **真缺口**（不变量 4 的例外条件没被测） |
| m07 | `afterRedefineFailed` 弹出暂存补丁 + 记 `FieldLedger`（不变量 5） | 部分：`InitFixBatchLoopTest` 在 teardown 里调用该函数（从不作为被断言对象）、`ValueTypeReplayWiringTest` 只断言"replay 任务不得进台账"（负向） | **真缺口**（"失败即注销并记账"的正向终局无断言） |
| m11 | `AnonHostResolver.groupHost` 采用更长的已知宿主名 | `AnonHostResolverTest` 存在，但没走到 `knownNames` 非空 + 更长父名的分支 | **真缺口**（同名测试给了"已覆盖"的错觉） |
| m13 | `METHOD_HASH_CACHE` 弱键 | 无：只有 `DeepNestProbe` 提到方法哈希，且不涉及缓存键生命周期 | **真缺口**（属内存/弱引用契约） |

共同的读法：5 条缺口全部集中在"**跨轮次生命周期**（弱键、缓存键、失败后注销）与**窄判定例外**
（`BootstrapMethodError` 的 cause 分类）"，而这类行为在纯 JVM 单测里难以自然触发——它们更接近
`initFixOracle` / `p05` / `RetryBookkeepingProbe` 那一层（本图谱只覆盖 `:tests:test`，见 §5）。

### 4.1 m05 重测（AF2，2026-12-01，`REBUILD=1`）

变异照 §3 原文：`InitFix.PENDING` 的 `Collections.synchronizedMap(new WeakHashMap<>())` →
`Collections.synchronizedMap(new java.util.IdentityHashMap<>())`。载体
`tests/adversarial/pending-lifecycle` 用 `REBUILD=1 bash …/run.sh --strict` 跑（**显式重建 jar**，
`run.sh` 自己也检 `core/src` 比 jar 新就重建；上一轮 `mut-20261201082127-367d` 就是没重建造成的假存活）。

| 读数 | 基线（`WeakHashMap`） | 变异后（`IdentityHashMap`） |
|:--|:--|:--|
| `indirect-graph.gc.hostCollected` / `loaderCollected` | `true` / `true`（`gc.rounds=1`，`33ms`） | `false` / `false`（`gc.rounds=347`，`30054ms`） |
| `weakkey-map-cleanup.cleanup.sizeAfterCollection` | `0`（`sizeWhileLive=1` → `enqueuedWithinBudget=true`，`33ms`） | 取不到：`enqueuedWithinBudget=false`，`30075ms` 后 `failure=the host class was not collected within 30000ms` |
| `dual-loader.dual.pendingAfter` | `1`（`enqueuedWithinBudget=true`，`37ms`） | 取不到：`gcEnqueued=false`，`30019ms` |
| 载体总判定 | `PENDING-LIFECYCLE OK`（15 行全 OK），exit 0 | 三行 `INCONCLUSIVE`，`PENDING-LIFECYCLE INCONCLUSIVE`，**exit 3** |

判定：**m05 仍是 survived，但不再是"无任何观测差异"**。载体确实观测到弱键契约被破坏（类不再被回收、清理逻辑
无从检查），但把它归为 `INCONCLUSIVE` 而不是红：从外部无法区分"值图把 key 钉住了"与"GC 在 30s 内没跑到"，
判红需要一条未经证实的假设（`C4` 明确禁止为了凑结论改预期）。要把它变成**可命名的红**，需要能证明"这些引用
在运行期可达"的独立证据（例如把 §2 的值图审计搬到运行期并对 key 直接做 `Reference` 探针），属后续工作。

## 5. 边界（这张图谱能说什么、不能说什么）

- 只覆盖 `:tests:test`（1527 用例 / 234 个类）。第二/三档（`e2eProbe`、`initFixOracle`、`p05-probe`、
  `dcevmProbeSuite`、nightly 探针）**没有跑**，所以 survived 只表示"JUnit 层无信号"，不表示"整个仓库无信号"。
- 每条变异是**单点行为变异**（8 条 killed 全部编译通过并真的执行了用例）；多行联动变异、类型级删除不在本轮范围。
- 观测到并已处理的运行期异常：一次被外部中断的 sweep 留下过半截 XML 与崩溃的工作进程，之后的 run 出现
  `java.io.EOFException` / `ClassNotFoundException` 假失败。处理方式是**作废那批结果、清空 `test-results`、
  改用 `--no-daemon` 重跑全部 13 条**（本文数据全部来自重跑后的干净一轮），并把"构建失败但零失败用例"标成
  `INCONCLUSIVE`。这也是 `run.sh` 里 `rm -rf tests/build/test-results/test` 与 `--no-daemon` 的由来。
- 时间口径：单轮 149–157 s（13 轮同机同口径，串行）；基线 3m58s 是另一口径（首轮含编译/夹具），不与单轮混用。

## 6. 复现

```bash
# 全量重跑（约 13 × 2.5 分钟，串行；可中断后用同一命令续跑，已判定的行会被跳过）
bash tests/adversarial/mutation-redmap/run.sh

# 只跑一条 / 从已有结果出报告（不碰 core/）
bash tests/adversarial/mutation-redmap/run.sh --only m06-linkage-isolatable
bash tests/adversarial/mutation-redmap/run.sh --summary
```
