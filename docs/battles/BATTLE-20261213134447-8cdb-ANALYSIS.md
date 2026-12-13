# 战报 · 战役 battle-20261213134447-8cdb

> **文档类型**：审计记录（战役实证战报；全局实现状态以 [docs/status.md](../status.md) 为准）

> 生成时间 2026-12-13T13:52:07.266Z · 阶段 reported · 基线 main@6cfa30f · 证据 12 条（已作废 0）

## 1. 目标
修掉 @OnReload 的轮次去重并发缺陷：把「本轮」从进程级静态集合改为每轮一个对象（BatchHotswapExecutor.ReloadRound），由派发方创建并被任务捕获，使异步主线程派发（Arc app.post）下两轮不再互相擦除／压制，同时让外部 JDWP 重定义的单类入口自带新轮；配回归测试（排队派发下两轮各跑一次、外部重定义紧跟一批之后仍执行）、变异检查（改回共享状态必红）、真机探针与全量 check。并修正两处与产物事实相矛盾的文档：Gradle 插件文档声称 agent 可运行于 JDK 8（实测产物为 Java 11 字节码 major 55，docs/status.md 亦写明运行期下限 JDK 11）；README/README_EN 声称孤儿 Lambda 只能降级返回零值（非 void 孤儿在存活判定通过时默认保留上一轮方法体）。禁止改测试预期去迁就缺陷，禁止把未执行项写成通过。

## 2. 批次结果
| 批次 | 标题 | 耦合 | 状态 | 提交数 | 探针(通过/终态) | 红基线 | 变异(击杀/总) | 合流 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| O1 | O1 @OnReload 轮次隔离（跨轮去重状态不再共享） | high | merged | 1 | 4/4 | 0 | 2/2 | ✓ |
| O2 | O2 文档与产物事实对齐（JDK 8 声明 / 孤儿 Lambda 零值声明） | low | merged | 1 | 3/3 | 0 | 0/0 | ✓ |

### 2.1 台账口径
- **终态探针**：`expect_exit=0` 的活跃探针，计入 `通过/终态` 分母；同一 batch+label 只有最后一条是终态。
- **红基线**：`expect_exit≠0`，只证明“期望失败确实发生”（TDD 红基线），单独计数，**不进终态分母**。
- **已作废**：`battle_invalidate` 排除；**SUPERSEDED**：被同 batch+label 的后续证据覆盖，均不计入终态。

### 2.2 结构变更摘要（git diff --numstat，客观事实）
| 批次 | 文件 | +/- | 标记 |
| --- | --- | --- | --- |
| O1 | README.md | +1 / -1 |  |
| O1 | README_EN.md | +1 / -1 |  |
| O1 | gradle-plugin/README.md | +1 / -1 |  |
| O2 | CHANGELOG.md | +0 / -11 |  |
| O2 | core/src/remold/BatchHotswapExecutor.java | +27 / -49 |  |
| O2 | docs/status.md | +1 / -1 |  |
| O2 | tests/src/remold/OnReloadQueuedDispatchRoundTest.java | +0 / -113 | ⚠ 测试/构建/CI |
| O2 | tests/src/remold/RedteamRuntimeBytecodeRegressionTest.java | +6 / -3 | ⚠ 测试/构建/CI |

> ⚠ 有 2 个测试/构建/CI 相关文件被改动：主指挥官应追问是否削弱了断言或门禁（diffStat 只陈述事实，不做裁决）。

## 3. 不变量证据矩阵
| 不变量 | 声明 | 覆盖证据 |
| --- | --- | --- |
| R1 | @OnReload 的去重状态按轮持有：同一批共享一份（跨类去重仍生效），任意两轮互不共享 | 202612131346, 202612131346, 202612131351 |
| R2 | 异步派发下两轮排队任务不会互相压制：同一类在两轮里各执行一次回调 | 202612131346, 202612131351 |
| R3 | 外部 JDWP 重定义的单类入口自带新轮，不继承上一批的去重键 | 202612131346, 202612131351 |
| R4 | 文档对运行期 JDK 下限与孤儿 Lambda 保留语义的陈述与产物/实现一致 | 202612131347, 202612131351 |

### 3.1 变异语义锚点（变异点 → 变红用例 → 不变量）
| 批次 | 变异点 | 变红用例 | 不变量 |
| --- | --- | --- | --- |
| O1 | core/src/remold/BatchHotswapExecutor.java: 		final ReloadRound round = ReloadRou…<br>core/src/remold/BatchHotswapExecutor.java: 	static void processAnnotationsIntern… | /home/ubuntu/remold/.battle/worktrees/20261213134447-8cdb/o1/core/src/remold/Bat…<br>FAILURE: Build failed with an exception. | R1, R2, R3 |
| O1 | core/src/remold/BatchHotswapExecutor.java: 		static ReloadRound create() { 			re… | 2 tests completed, 2 failed<br>FAILURE: Build failed with an exception. | R1, R2, R3 |

## 4. 实证台账（压缩）
- [ev-20261213134626-339f] probe 批次 O1 · exit 0 · PASS · stdout 4c11cf4fd7db
- [ev-20261213134636-31e0] probe 批次 O1 · exit 0 · PASS · stdout 086fb370a201
- [mut-20261213134642-f5fe] mutation 批次 O1 · killed · 基线 0 → 变异 1 · 不变量 R1,R2,R3
- [mut-20261213134700-8bdb] mutation 批次 O1 · killed · 基线 0 → 变异 1 · 不变量 R1,R2,R3
- [ev-20261213134737-e6bb] probe 批次 O2 · exit 0 · PASS · stdout da4eab3e481f
- [mrg-20261213134743-a150] merge 批次 O1 · OK · fa1db2d
- [mrg-20261213134743-373e] merge 批次 O2 · OK · 4105e6a
- [ev-20261213134814-21c5] probe 批次 O1 · exit 0 · PASS · stdout 0b3de44c6717
- [ev-20261213134818-e15a] probe 批次 O1 · exit 0 · PASS · stdout 8b612986fceb
- [ev-20261213134821-126d] probe 批次 O2 · exit 0 · PASS · stdout 709b45f7f28b
- [ev-20261213134821-ef16] probe 批次 O2 · exit 0 · PASS · stdout e3b0c44298fc
- [ev-20261213135112-4d9b] probe 批次 - · exit 0 · PASS · stdout 2032adf652a9

## 5. 机械缺口与风险 (0)
- 无

## 5.1 已接受局限 / 挂账债务 (12)
- **缺陷是真实存在的，不是理论风险**：`@OnReload` 的"本轮去重"原先是两个进程级静态集合 + 派发前 `clear()`。`postToMain` 在 Arc 上装的是 `arc.Core.app.post`（异步，任务到下一帧才跑），于是"本轮开始"作用于派发线程、"是否已跑过"在执行线程读取，两轮会互相擦除／压制。**复现读数：同一类连续两轮、排队后统一排空 ⇒ `hits` 期望 2 实得 1**（`OnReloadQueuedDispatchRoundTest`，修复前红）。
- **同一根因的第二处，不需要异步也会中**：`scheduleDeferredPostRedefine`（外部 JDWP 重定义）调单类入口 `processAnnotationsInternal(clazz)`，该入口**从不清空**去重状态 ⇒ 紧跟一批之后的外部重定义继承上一批的键，回调被静默跳过。回归用例 `externalRedefineAfterABatchStillRunsTheCallback` 覆盖此形态。
- **修法是让"轮次"成为对象**：`BatchHotswapExecutor.ReloadRound`（`invoked` + `invokedPerInstance`）由派发方创建、被任务捕获；同一批共享一份（跨类去重不变：`@JvmStatic` 转发器与目标共键、父子覆写同实例只跑一次），跨轮不共享。单类入口自带新轮。删除 `resetReloadInvocationStateForTest()`，原先把"同一批父子两趟"写成两次单类调用的测试改为**显式共享一个 round**（不是放松断言，是把测试建模成真实批次形态）。
- **变异 1/1 KILLED，但第一次是偶然红，已记账重做**：首轮改写引用了不存在的 `SHARED_ROUND` ⇒ 编译失败（`cannot find symbol`），红的原因错误，**不证明区分力**；重做为一个能编译的变异（`create()` 改成交出同一个进程级单例 = 旧行为）⇒ `2 tests completed, 2 failed`。按原字节恢复。
- **真机不回归**：`:tests:onReloadJvmStaticProbe` 在 **JBR 21.0.8**（`-XX:+AllowEnhancedClassRedefinition`）**8/0**，覆盖转发器与目标共一次、真静态体与无关实例回调各一次、其他类不触发。
- **union 全量**：`./gradlew check` 在集成树 **exit 0**，**1581 用例 / 0 失败 / 0 跳过**（基线 `hstestMinTests=1579` + 本次新增 2 例）。
- **文档修正 1（JDK）**：`gradle-plugin/README.md` 原写 "JDK 8+，agent 运行于 JDK 8/11/17/21/25"。实测产物为 **Java 11 字节码（major 55）**：在批次树里现编 `remold-api-*.jar` 读首类 major=55，主树另测 `remold-core-*-raw.jar` 与 `remold-gradle-plugin-*.jar` 同为 55；`docs/index.md` §desugar 与 `docs/status.md` §4.1.3 均写明运行期下限 JDK 11、**JDK 8 无法加载产品代码**。已改为 JDK 11+ 并写明证据来源。
- **文档修正 2（孤儿 Lambda）**：`README.md` / `README_EN.md` 原写"普通业务线程持有的 `CallSite` 只能降级返回零值"。实现事实：非 void 孤儿**默认保留上一轮方法体**（`-Dremold.agent.orphan_retain_body` 默认 true），前提是存活判定证明旧体引用的成员都还在且不指向本轮已更新的嵌套 lambda；`void` 孤儿默认回退空体（`-Dremold.agent.orphan_retain_void=true` 可开）；保留体与嵌套 lambda 混跑会 `warn`。已按此改写中英两版。
- **O2 的判据是双向的**：既断言新句子存在，也断言旧句子不存在（`STILL CLAIMS JDK 8` / `STILL CLAIMS ZERO-ONLY` 会直接失败），避免只改一半也过。
- **未覆盖**：本轮没有在**真实 Arc 宿主**里跑双轮排队场景（没有 Mindustry 客户端载体）；复现用的是与 `arc.Core.app.post` 同形态的队列 dispatcher。真机上仍只有 `@OnReload` 单轮语义的 8/0 读数。
- **相邻但未修**：`scheduleDeferredPostRedefine` 的 20 ms 延迟任务仍可能落到**下一个测试/下一批**的派发器上（PR #166 的 `4a4235f` 已从测试侧回避该形态）。轮次隔离不消除这种"迟到任务"，只是让迟到任务不再压制别的轮次。
- **§2.2 的文件归属被工具按位置配错了，以本条为准**：真实提交是 `O1 = 68bc73f`（`core/src/remold/BatchHotswapExecutor.java`、`tests/src/remold/OnReloadQueuedDispatchRoundTest.java`、`tests/src/remold/RedteamRuntimeBytecodeRegressionTest.java`、`CHANGELOG.md`、`docs/status.md`）与 `O2 = 6fe39f2`（`README.md`、`README_EN.md`、`gradle-plugin/README.md`）。战报 §2.2 把两组文件挂到了相反的行上（因为两批的 cherry-pick 落在分支上的先后与批次编号相反）。**不要按 §2.2 判断哪一批动了测试**——动测试与产品代码的是 O1。

## 6. 下一步
- 可执行 battle_audit 复核；通过后 battle_seal 结案。
