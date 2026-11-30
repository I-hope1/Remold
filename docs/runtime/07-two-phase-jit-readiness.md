# twoPhaseProbe 的 JIT 前置就绪探测（tier-4 实测，JBR 21 真机）

> 文档类型：实测记录。这里只记读数与口径；实现状态、残余风险以 [`docs/status.md`](../status.md) 为准。

## 1. 要回答的问题

`TwoPhaseProbe` 的 JIT 场景只有在 `jit.C::loop` **真的**有 level-4 版本时才成立：redefine 窗口里必须有
一个已编译的分配点可被失效，否则 `cid > 0` 的终局断言无对象可断言。CI 冷 runner 上偶发
`cid=-1`，即"调用次数够了"被当成"已编译"。

本文件记录三件事的实测读数：① 旧前置（睡等整文件扫描）为什么会自己制造抖动；② 新的就绪探测在
正常档下的实际就绪延迟；③ 故意让 tier-4 不可达时，探针是否**显式 FAIL**而不是卡死或假绿。

## 2. 旧前置的两个缺陷（实测定位）

| # | 缺陷 | 观测 |
|:--|:--|:--|
| 1 | **等待期超时后 `WARN ... continuing`**，主场景随后照常断言 `cid > 0` | 冷 runner 上该断言红，日志里只有 `no level-4 version ... within 30s; continuing`，把"前置缺失"降级成噪声 |
| 2 | **轮询自己制造抖动**：每 50 ms 用 `Files.readString` 读整份 `compilation.log` 再逐行跑正则 | 一次实测里，某次探测连续 400 轮（12.3 s、2000 万次调用）仍未就绪，而同期 `compilation.log` 的 432 行新增几乎全来自轮询代码自己（`java.util.regex.Pattern` ×25、`java.lang.String` ×15、`java.nio.*`、`Files`）——轮询把 C2 队列占满，正是它在等的那个方法排不上 |
| 3 | **两个时钟域混用**：日志时间戳是"JVM 启动以来纳秒"，代码却拿 `System.nanoTime()` 当上下界 | 首版实测：46 200 000 次调用 / 30 s 仍报 `NOT ready`，因为所有日志行的 `ts` 都小于 `System.nanoTime()` 的界 |

## 3. 现行机制（契约）

- **有界就绪探测**：每批 `WARM_BATCH_CALLS = 50 000` 次短调用（方法级调用计数器才驱动整方法 C2 编译；
  一次长循环只产生 OSR 版本），每批后读**增量日志**判断是否出现该方法的 level-4 行。
- **双上限**：墙钟 `TIER4_BUDGET_MILLIS = 30 000` 与批次 `TIER4_MAX_BATCHES = 400`，任一触顶即返回
  `ready=false` 并带上缺口说明（缺哪条前置、跑了多少调用 / 多久 / 多少批、`compilation.log` 有几行、
  是否被 JVM 开关判死）。实测 400 批先于墙钟触顶（约 8.7–9.1 s / 2000 万次调用）。
- **双过滤的就绪判据**：一行只有同时满足「在游标排空之后写入」与「行内时间戳 ≥ 本次探测开始」才算数。
  只用一个都会误判——前者会被上一段场景迟刷的行骗过（实测：某次对照腿在 10 ms 就"就绪"，随后自己窗口里
  却找不到 cid），后者会被同一方法名在前一个样本里的旧编译行骗过。
- **确定性重试一次**：未就绪则**重建样本**（新 `URLClassLoader` + 新 `jit.A/C` + 新句柄）再探测；
  两次都不就绪 → `check(false, ...)` 显式 FAIL，**不跳过断言、不降级为 PASS**。
- **增量游标**：`LogCursor` 只读上次读过之后追加的字节（保留跨读的半行），每轮轮询代价 O(追加量)。
- **时钟域**：日志比较一律用 `jvmUptimeNanos()`（`RuntimeMXBean.getUptime()`，与 `-Xlog:uptimenanos`
  同域）；`System.nanoTime()` 只用于墙钟预算。
- **终局判据不变**：就绪后照旧 `redefine` → 再暖机 → 用**窗口前的 level-4 cid + 窗口内该 cid 被失效次数**
  作为业务终局断言；`cid` 的下界是**本样本**的启动时刻。

## 4. 读数（同一台机、同一 JBR 21、同轮次同口径）

正常档 `./gradlew :tests:twoPhaseProbe -Pp05.jbr=/opt/idea/jbr`，连跑 5 次（runs 3/5/6/7/8），
每次三个 JIT 样本（主场景 + body-only 对照 + structural 对照）：

| 读数 | 值 |
|:--|:--|
| 探针结果 | 5/5 次 `passed=72, failed=0`，退出码 0 |
| 样本总数 | 15 |
| 首次探测即就绪 | 14 / 15 |
| 走重试后成功 | 1 / 15（run7 的 body-only：首次 400 批 / 8.7 s 未就绪 → 新样本 62 ms 就绪，场景仍绿） |
| 成功那次就绪延迟 | 38 – 378 ms |
| 成功那次调用数 | 50 000 – 750 000 |

- 就绪延迟与调用数都是**同一进程已跑完前序场景**（C2 有历史负载）的条件下的实测值；判据只用"是否就绪"，
  不用耗时，所以不做性能结论。
- 一次未加双过滤时的实测反例（run4）：structural 对照在 10 ms 读到上一段场景迟刷的 level-4 行，
  随后自己窗口里 `cid=-1`，探针 `passed=71, failed=1` 退出码 1 —— 这正是"到达≠本样本产生"的直接证据。

反空转对照 `-Pp05.jvmArgs="-XX:TieredStopAtLevel=1"`（tier-4 人为不可达）：

- 每个 JIT 场景走满 **2 个新样本**，每个样本触顶批次上限 400 批 / 约 8.7–9.1 s（2000 万次调用），随后
  `[FAIL] tier-4 precondition missing ...: ... tier 4 is unreachable: the JVM runs with
  -XX:TieredStopAtLevel=1; ... — the scenario is NOT skipped ...`；
- 整探针 `passed=59, failed=3`（3 = 主场景 + 两个对照的 JIT 前置），进程退出码 1，未卡死、未假绿；
- 正常档与不可达档在"就绪 / 不就绪"上稳定翻转，说明判据由**实测的 level-4 行**驱动，而不是由调用次数
  或时间窗猜测。

## 5. 边界

- 就绪判据依赖 `-Xlog:jit+compilation` 通道（`tests/build.gradle` 的 `dcevmProbe` 逐条探测后下发）：
  若某运行时拒绝该选择器，探针会打印"证据通道缺失"并 FAIL，而不是把缺失当成就绪。
- level-4 行的正则同时接受整方法（`jit.C::loop (25 bytes)`）与 OSR（`jit.C::loop @ 2`）两种形态：
  两者都是该方法的编译版本、都带 cid；主场景的终局断言仍然只认"窗口前最后一次 level-4 cid"。
- 本文件只覆盖 JBR 21 的实测；JBR 17 / 25 上的行为沿用同一判据（不依赖版本内部 API），未在本机复测。
- 重试上限固定为 2 个样本：这是"确定性重试一次"的契约，不是可调参数；若两次都缺前置，正确行为是
  报红并把缺口写清楚，而不是继续加预算。
