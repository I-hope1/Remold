# 死分支修复记录 · `MixinHotSwap` JVM 级失败归因被空分支吞掉

> **文档类型**：实测记录（只登记读数与修复；机制状态以 [`docs/status.md`](../status.md) 为准）

## 1. 缺陷现场

`plugin-mixin/src/remold/mixin/MixinHotSwap.java` 的 `flushPendingTargets` 里，同一谓词被写成两条相邻 `else if`，
第一条体为空（一次合并残留）：

```java
} else if (RemoldAgent.lastRedefineFailedAtVmLevel() || RemoldAgent.isVmRedefinitionPoisoned(name)) {
} else if (RemoldAgent.lastRedefineFailedAtVmLevel() || RemoldAgent.isVmRedefinitionPoisoned(name)) {
    // … RESTART the client. This is NOT a LayoutGate rejection.
```

## 2. 不可达证据（两条独立）

**谓词是纯读取**（不是"可推断"，是读实现确认后由实测排除副作用）：
`lastRedefineFailedAtVmLevel()` 返回 `static volatile boolean LAST_REDEFINE_VM_LEVEL_FAILURE`
（`core/src/remold/RemoldAgent.java:678`，纯读）；`isVmRedefinitionPoisoned(name)` 是
`VM_POISONED_CLASSES.contains(name)`（`:672`，`ConcurrentHashMap` 纯查询）。两者都不修改状态，
因此"两次求值结果可能不同"这条使分支可达的唯一途径不成立。

**字节码级**：对编译产物 `plugin-mixin/build/classes/java/main/remold/mixin/MixinHotSwap.class` 的
`flushPendingTargets` 做指令扫描，统计链上 `lastRedefineFailedAtVmLevel`/`isVmRedefinitionPoisoned` 调用数：

| 版本 | 谓词调用数 | 结论 |
|:--|:--|:--|
| 修复前（把空分支临时放回后重编译） | **4**（2 副本 × 2 谓词） | 两个相邻同谓词块 |
| 修复后 | **2**（1 副本 × 2 谓词） | 单块 |

同一条修复后窗口的实测（ASM 指令索引）：`@421 JUMP 153 → 429`、`@427 WARN`、`@428 JUMP 167 → 446`、
`@432 ENHANCED` —— JVM 级失败的 `warn` 在 `isEnhancedHotswapEnabled` **之前**且可达。

`else if` 链是顺序求值的短路结构：第一个谓词为真时跳转越过**整条链**（含第二副本的 body），为假时两个副本同假。
两种取值下第二副本 body 都没有入边 —— 这就是"空体副本吞掉了带 warn 的那条"的机制。

**动态级（已取到）**：`tests/src/remold/mixin/DeadBranchDynamicTest.java` 用产品自带的测试钩子
`RemoldAgent.swapInstrumentationForTest(...)` 装入一个**记录式 `Instrumentation`**（不在任何地方 stub 判定链），
其 `redefineClasses` 抛 `InternalError` —— 正是该分支要归因的那类失败；再用反射把目标排进真实的 `PENDING`
并调用真实的 `flushPendingTargets`，捕获产品自己打印的 warn：

| 版本 | 捕获到的归因文案 | 断言 |
|:--|:--|:--|
| 修复前（空分支临时放回） | `Target class … could not be redefined after re-weaving: structural changes require JBR with DCEVM, or restart the client`（走的是**兜底分支**，不是 JVM 级归因） | **红** |
| 修复后 | 含 `RESTART the client` 与 `NOT a LayoutGate rejection` 的 JVM 级归因文案 | 绿 |

前置还踩到一条：把运行期基线塞成垃圾字节会让 access gate 先拒（`[ACCESS-GATE] … access alignment failed`），
根本到不了 JVM 调用；改用"内存基线返回 2 / 磁盘类返回 1"这种**合法但不同**的字节后才真正触发 `redefineClasses`。
这条记在这里，免得后来者以为"随便造点字节就能测这个分支"。

## 3. 修复

删除空的那一条 `else if`（**1 行删除**，`git diff --stat` = `1 file changed, 1 deletion(-)`），
保留带注释与 warn 的那条。没有改动任何其它 `else if`。

## 4. 先红后绿

回归断言：`tests/src/remold/mixin/DeadBranchReachabilityTest.java`（两条用例）
—— ①链上谓词调用数必须为 2；②不存在"两个相邻同谓词块"（死分支签名），并打印出错时的指令窗口。

| 阶段 | 读数 |
|:--|:--|
| 修复前（未改代码，新增测试） | `2 tests completed, 2 failed`（`jvmLevelFailureBranchIsEvaluatedExactlyOnce`、`noEmptyBranchPrecedesTheAttributionWarning` 均 FAILED） |
| 修复后 | `BUILD SUCCESSFUL`（同两条用例通过） |

## 5. 变异

`battle_mutation` revert（`paths` 只含 `plugin-mixin/src/remold/mixin/MixinHotSwap.java`）：移除这行删除后，
两条回归断言必须重新变红 —— 即与上表"修复前"一致。

## 6. 边界

- 动态证据未取到（§2）：本批证明的是**编译产物中该 body 无入边**。真实 `InternalError` 路径下的文案变化
  仍需一次真机/agent 环境的复现才能算闭环，本批不宣称"已观察到文案改变"。
- 修复不改变任何拒绝判据，只改归因文案的可达性：`isEnhancedHotswapEnabled` 分支的触发条件集合缩小了一项
  （原本被误吞的 JVM 级失败不再落入其中）。

## 7. 附记：`BuildTriggerTest` 的间歇性红

DB 批次验收中该用例红过一次，测的是 marker/fallback 时序，与本次一行删除无关；隔离复跑全绿，故不改动它，只登记读数以便将来判定。

- **红的一次**：全量 `:tests:test` 中 `BuildTriggerTest.markerIsIndependentOfTheFallbackWindowValue` FAILED（`BuildTriggerTest.java:163`），同批另有一例 `secondMarkerDoesNotResweepFilesAcceptedByTheFirst`；其余 1533 例通过。
- **隔离复跑**：`./gradlew :tests:test --tests "*BuildTriggerTest" --rerun-tasks`，两次，均 0 失败；再加一次不带 `--rerun-tasks` 的单类跑，亦绿。
- **隔离方式**：单类 + `--rerun-tasks` 强制重跑，排除"UP-TO-DATE 假绿"；对照是全量重跑一次即绿（`ev-20261202061648-695e`）。
- **触发条件**：若该用例**再红一次**，即按"不再偶发"单独立项排查——届时先查它与其他用例共享的静态/时序状态（本批新增的 `DeadBranchDynamicTest` 已还原 `logger`/`inst`/`PENDING`/`bytecodeCache`/VM 失败标志，仍不能排除其残留）。
