# P0.5 JIT tier-4 前置未达：FAIL → INCONCLUSIVE（三态判定）

> **文档类型**：实测记录（实现状态与风险登记见 [`docs/status.md`](../../status.md)）
>
> 本文件只登记本轮读数（退出码、关键输出行、哈希、命令），**不登记交付状态**；机制状态以 [`docs/status.md`](../../status.md) 为唯一真相源。
> 批次：战役 `battle-20261210045634-c28a` · X1；worktree `.battle/worktrees/20261210045634-c28a/x1`；基线 `feat/ci-build-x02` = `47fa99b`。
> 载体：`tests/src/TwoPhaseProbe.java`（`./gradlew :tests:twoPhaseProbe -Pp05.jbr=<jbr>`）；调用方翻译层：`tests/build.gradle`。

## 1. 现象与首次失败原文

CI 的 `P0.5 Probe (JBR 17)` 首轮 **FAILED**，同一 commit 重跑后 11/11 全绿（历史记录保留，未改写）。失败行由 Lead 转述的 CI 日志原文：

```
[FAIL] control structural: tier-4 precondition missing for jit.C::loop after 2 fresh sample(s):
       no level-4 compilation line for jit.C::loop after 20000000 call(s) in 8170ms (400 batch(es))
```

**本轮未重跑该 CI run**，因此上两行是**引用**（父链接/重跑记录在 CI 侧，不在本批次证据里）；本文件 §4 的三态读数全部是本轮在本机 JBR 21 上真跑得到的。

问题不在"tier-4 没达到"本身（预热与采样上限是有界协议的一部分，超界是合法结果），而在于**超界被写成了行为断言失败 `[FAIL]`**：
`awaitTier4(...)` 返回 `sample == null` 时调用 `check(false, ...)`，于是

- 未执行任何依赖 tier-4 的断言的一次运行，被计成 `failed`；
- 载体退出码 `1`，与"两阶段机制坏了"完全同码，调用方无法区分；
- 语义上把"这一轮没测到"冒充成"测到了并且坏了"。

## 2. 三态定义与实现点

| 状态 | 判据 | 载体退出码 | 计数 | 相关断言 |
|:--|:--|:--:|:--|:--|
| `PASS` | 所有前置达成 + 所有**已执行**断言通过 | `0` | `passed` 累加 | 全部执行 |
| `FAIL` | 至少一条**行为**断言不成立（与前置无关） | `1` | `failed` 累加 | 全部执行 |
| `INCONCLUSIVE` | 有界协议内前置未达（本轮：tier-4） | `2` | `inconclusive` 累加 | **不执行**、也不宣称执行 |

实现点（`tests/src/TwoPhaseProbe.java`）：

| 位置 | 改动 |
|:--|:--|
| 载体契约常量 | `EXIT_PASS = 0` / `EXIT_FAIL = 1` / `EXIT_INCONCLUSIVE = 2`，三态**不再共用**退出码 |
| `inconclusive(reason, detail)` | 新出口：只增 `inconclusive`，**既不加 `passed` 也不加 `failed`**，并打 `[INCONCLUSIVE] reason=...` |
| `scenarioJitWarmup`（主场景） | `sample == null` → `inconclusive("jit-tier4-not-reached", ...)` 后 `return`，不进入断言块 |
| `scenarioJitControl`（两条对照） | 同上，`scenario=control-<label>` |
| `verdict()` + `main` 汇总 | `FAIL > INCONCLUSIVE > PASS` 的优先级；`failed > 0` 一律 `exit 1`，`inconclusive > 0` 且无失败才 `exit 2` |
| `samplingProtocol()` / `runtimeFingerprint()` | INCONCLUSIVE 行内自带采样口径与运行环境，便于事后归属 |

保留不变（硬边界）：

- `WARM_BATCH_CALLS = 50000`、`TIER4_MAX_BATCHES = 400`、`TIER4_BUDGET_MILLIS = 30000`、`TIER4_ATTEMPTS = 2` **一个都没改**：不为求绿放宽预热/重试；
- 前置未达时依赖 tier-4 的断言**仍然不执行**（原文的提前 `return` 保留），只是不再把它们记成失败；
- INCONCLUSIVE 不折成 `ENV_SKIP`：探测确实在本机跑过，只是没能建立前置，必须给出独立码而非绿。

INCONCLUSIVE 行原文（本轮读数，一行即含采样数与环境）：

```
[INCONCLUSIVE] reason=jit-tier4-not-reached — scenario=main, tier-4 precondition missing for jit.C::loop
after 2 fresh sample(s): no level-4 compilation line for jit.C::loop after 20000000 call(s) in 8546ms
(400 batch(es)); tier 4 is unreachable: the JVM runs with -XX:TieredStopAtLevel=1; compilation.log holds
9874 line(s), 2 of them for jit.C::loop; protocol=bounded(batchCalls=50000,maxBatches=400,
budgetMillis=30000,freshSamples=2); assertions-not-executed=6 (…); jdk=OpenJDK 64-Bit Server VM
21.0.8+9-b1163.69 (java.version=21.0.8, vendor=JetBrains s.r.o.), os=Linux/aarch64, cpus=4,
jit-switches=-XX:TieredStopAtLevel=1
```

## 3. 退出码与调用方改动

载体声明三码，调用方必须**逐态**处理。本轮只改了 Gradle 翻译层（`tests/build.gradle` 的 `tasks.named("twoPhaseProbe")`），**未改** `.github/workflows/*.yml`：

| 载体退出码 | 调用方看到的 | 判定 |
|:--:|:--|:--|
| `0` | `[twoPhaseProbe] P0.5 status=PASS probe-exit=0`，任务成功 | job 绿 |
| `1` | `[twoPhaseProbe] P0.5 status=FAIL probe-exit=1` + `GradleException: … status=FAIL: the probe exited 1` | job 红，原因指名 FAIL |
| `2` | `[twoPhaseProbe] P0.5 status=INCONCLUSIVE probe-exit=2` + `GradleException: … status=INCONCLUSIVE: the probe exited 2` | job **红**（不绿），原因指名 INCONCLUSIVE |
| 其它 | `P0.5 status=PROBE-ERROR probe-exit=<n>` | job 红，且明确不是 P0.5 判定（harness 异常/被杀） |

要点：

- `ignoreExitValue = true` + `doLast` 读出载体真实退出码后**重新抛出带状态的异常**：Gradle wrapper 自己只会给 `1`，若不做这层翻译，"FAIL 与 INCONCLUSIVE 都 job 红"就无法从日志区分；翻译层让每个状态各有一条可 grep 的 `P0.5 status=` 行，并且**没有把 INCONCLUSIVE 变绿**。
- workflow YAML 未改：CI 现有步骤 `./gradlew :tests:twoPhaseProbe …` 因此不需要改期望；它的 job 结论仍是"非零即红"，但**红的原因**由状态行指名。若要把状态再往 workflow 层暴露（例如 step summary / 单独 label），属 CI 接线批次的写域，不在本批次边界内。
- 载体两个既有 `[SKIP]` 早退路径（`P05Agent`/`LibTool` 不可用）**未改**：它们在三态之外，是"探针根本无法启动"的环境路径，本轮未实测、也未宣称已归类——见 §7 的残余缺口。

## 4. 三态对照实测

同轮次、同机、同口径（JBR 21.0.8 `jbr-21`，Linux/aarch64，4 cpus，`-XX:+AllowEnhancedClassRedefinition`，`-Xlog:jit+compilation=debug:...:uptimenanos`）。载体用同一条 runner 直跑（退出码即载体自身声明的码，不经过 Gradle 折码）。

| # | 对照 | 构造方式 | 载体退出码 | 关键读数 |
|:--:|:--|:--|:--:|:--|
| 1 | PASS | 原样跑，tier-4 可达 | **0** | `status=PASS, passed=72, failed=0, inconclusive=0`；`tier-4 ready: cid=4843 after 100000 call(s) in 43ms` |
| 2 | FAIL | **副本**里改一条行为期望（`v2:1,42` → `v2:1,43`），tier-4 可达 | **1** | `[FAIL] … [expected=v2:1,43, actual=v2:1,42]`；`status=FAIL, passed=71, failed=1, inconclusive=0`；3 条 tier-4 ready 行证明前置已达成；**无**任何 `INCONCLUSIVE reason=` 行 |
| 3 | INCONCLUSIVE | 原样跑 + `-XX:TieredStopAtLevel=1` 使 tier-4 不可达（有界协议不变） | **2** | `status=INCONCLUSIVE, passed=59, failed=0, inconclusive=3`；`reason=jit-tier4-not-reached` 出现 3 次；`20,000,000 call(s) / 400 batch(es) / 8546ms / 2 fresh sample(s)`；tier-4 依赖断言执行数 **0**（`warmed allocation site`、`warmed loop still produces`、`safepoint window must be visible` 三行均未出现） |
| 4 | 优先级 | 副本改一条**与 tier-4 无关**的期望（`v1:1` → `v1:9`）**且** tier-4 不可达 | **1** | `status=FAIL, passed=56, failed=3, inconclusive=3`：真有缺陷时 3 条 INCONCLUSIVE 不得把它降级 |
| 5 | 调用方绿腿 | `./gradlew :tests:twoPhaseProbe -Pp05.jbr=<jbr-21>` | gradle 0 | `P0.5 status=PASS probe-exit=0`；`status=PASS, passed=72, failed=0, inconclusive=0` |
| 6 | 调用方 INCONCLUSIVE 腿 | 同命令 + `-Pp05.jvmArgs="-XX:TieredStopAtLevel=1"` | gradle 1 | `P0.5 status=INCONCLUSIVE probe-exit=2`；`GradleException: … status=INCONCLUSIVE: the probe exited 2`；**无** `P0.5 status=PASS` 行 |

正负对照的闭合关系：

- PASS 的负对照 = #2（行为断言错 → 1，不是 0，也不是 2）；
- FAIL 的负对照 = #1/#5（断言全过 → 0，不是 1）+ #3（前置未达 → 2，不是 1：FAIL 不是"任何非零"的垃圾桶）；
- INCONCLUSIVE 的负对照 = #1（tier-4 可达 → 0，不是 2）+ #2（真有缺陷 → 1，不是 2）+ #6（调用方不得把它变绿）。

三行验收字面量（行首）：

```
CONTROL-PASS exit=0 · status=PASS, passed=72, failed=0, inconclusive=0（JBR 21，tier-4 cid=4843 after 100000 call(s) in 43ms）
CONTROL-FAIL exit=1 · status=FAIL, passed=71, failed=1, inconclusive=0（副本单条期望改为 v2:1,43，tier-4 已达成，无 INCONCLUSIVE 行）
CONTROL-INCONCLUSIVE exit=2 · status=INCONCLUSIVE, passed=59, failed=0, inconclusive=3（-XX:TieredStopAtLevel=1，20,000,000 calls/400 batches/8546ms/2 fresh samples，tier-4 依赖断言执行 0）
```

复现口径（副本一律在 `build/` 下的 scratch 目录，不改仓内断言）：

1. 取运行时 classpath：`./gradlew -I build/x1-logs/cp-init.gradle :tests:x1PrintTestCp -q`（init 脚本只打印 `sourceSets.main.runtimeClasspath`）；
2. 用与 Gradle 任务同一组 JVM 参数直跑 `TwoPhaseProbe`（`-javaagent:tests/build/p05/p05-agent.jar`、`-XX:+AllowEnhancedClassRedefinition`、三个 `--add-exports`、四条 `-Xlog:...:uptimenanos`、`-Dp05.logdir`、`-Dremold.path.libtool`、`-Dhstest.javac21`）；
3. #2/#4 的副本 = `cp tests/src/TwoPhaseProbe.java <scratch>/` 后**只改那一处期望**，`javac -proc:none --add-exports … -cp <cp>` 编到 scratch classes 目录并置于 classpath 首位；
4. #3/#6 不需要副本：`-XX:TieredStopAtLevel=1` 即让 tier-4 在既有有界协议内不可达。

## 5. 变异结果

`battle_mutation` 对 `tests/**` 路径一律拒绝（工具口径：revert/logic/patch 三条通道都判"变异必须打在被测实现上，改测试无法证明覆盖"）；本批次唯一实现文件就是 `tests/src/TwoPhaseProbe.java`，因此两个变异**手工施加**、用 `battle_probe` 记录真实读数，跑完按字节备份恢复并校验哈希。

| 变异 | 施加 | 期望（对照必须变红） | 实测 | 结论 |
|:--|:--|:--|:--|:--|
| M1 语义回退 | `inconclusive++` → `failed++`（前置未达按行为失败记账，即旧行为） | INCONCLUSIVE 对照不再得 2 | `carrier-exit=1`，`status=FAIL, passed=59, failed=3, inconclusive=0` | **killed** |
| M2 状态塌陷 | `EXIT_INCONCLUSIVE = 2` → `= 1`（INCONCLUSIVE 与 FAIL 同码） | INCONCLUSIVE 对照不再得 2 | `carrier-exit=1`，`status=INCONCLUSIVE, passed=59, failed=0, inconclusive=3` | **killed** |

- 恢复校验：施加前/后 `sha256(tests/src/TwoPhaseProbe.java)` = `4dd23d96…7b8c`（恢复后与备份一致），M1 的变异体哈希 `35f28ed0…6487`、M2 的变异体哈希 `ac7be4a2…22c1` 均已记入证据日志。
- 证据 id：`ev-20261210052037-3252`（M1）、`ev-20261210052209-3b40`（M2）。
- 语义锚点：变异点（前置未达的记账通道 / 状态退出码）→ 变红对照（#3 INCONCLUSIVE）→ 不变量 W1（三态各自可判、互不冒充）。

## 6. 保留的历史记录声明

本轮**未改写**任何既有记录：

- CI 的首次 `FAILED` 与重跑 `11/11` 绿：原样保留在 CI run 记录里，本文件只在 §1 引用，不作删除或覆盖；
- 既有探针的预热/采样上限、既有 `[FAIL]` 文案与既有断言：未放宽、未删减（§5 的 M1 变异体即旧行为，专门用来证明新对照能识别回退）；
- 证据台账：本轮所有 probe 记录（含两次被工具拒绝的变异尝试、一次 wrapper 口径修正）都保留在 `.battle/campaigns/battle-20261210045634-c28a/evidence/`，不删除。

## 7. 结论

1. **已观测**：tier-4 在既有有界协议内可达时，载体 `exit 0` 且 `status=PASS`（#1/#5）；行为断言不成立时 `exit 1` 且不产生 INCONCLUSIVE（#2）；有界协议内 tier-4 不可达时 `exit 2`，输出 `INCONCLUSIVE reason=jit-tier4-not-reached` 并带采样数（`20,000,000 calls / 400 batches / 8546ms / 2 fresh samples`）与运行环境（JBR 21.0.8 / Linux aarch64 / `-XX:TieredStopAtLevel=1`），且依赖 tier-4 的断言执行数为 0（#3）。
2. **已观测**：调用方翻译层把 `0/1/2` 变成三条可 grep 的状态行，`INCONCLUSIVE` 与 `FAIL` 都让 job 红、但原因不同，`PROBE-ERROR` 另列（#5/#6）。
3. **已观测**：两条语义回退变异都被击穿（§5）。
4. **推断（附前提）**：CI 首次失败的根因是 runner 上 tier-4 未在 400×5 万次调用内落地，**未在本轮复现该 CI 环境**（本机 4 cpus 上 tier-4 在 1–2 个 batch 内即达成，`8170ms` 那次未被复跑）；因此"CI 首轮红 = 前置未达"来自 §1 的日志原文与 Lead 转述，属引用级证据，不是本机实测。
5. **残余缺口**：载体两个 `[SKIP]` 早退路径（`P05Agent`/`LibTool` 不可用）仍返回 0，未纳入三态（本轮未触碰、未实测）；workflow YAML 未改，`INCONCLUSIVE` 在 GitHub job 结论上仍表现为"红"，只有日志能区分三态——把状态往 workflow 层暴露属 CI 接线批次的写域。
