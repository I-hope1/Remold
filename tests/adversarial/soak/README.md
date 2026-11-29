# T11/T09 连续热更 soak + 资源读数（战役 battle-20261129143301-13fa · 批次 J）

> 载体：`tests/adversarial/soak/`。一条命令运行全部场景：
>
> ```bash
> JBR_HOME=/opt/idea/jbr bash tests/adversarial/soak/run.sh          # 100 轮档（验收档）
> FULL=1 JBR_HOME=/opt/idea/jbr bash tests/adversarial/soak/run.sh   # 追加 1000 轮档
> ```
>
> 汇总退出码：全部场景 `PASS` 且无 hs_err / 看门狗超时 → 0；任一场景断言失败 / 崩溃 / 无判定 → 1。

## 1. 判什么、不判什么

本载体回答两个问题（对应缺口台账 #10 与 #9）：

| 问题 | 判据落点 |
|:--|:--|
| 连续热更 100 / 1000 轮后，业务语义是否仍正确、失败轮是否收敛 | 每轮业务终局：`Host.stamp()`（每轮唯一戳）、`Host.value()`（版本值）、`Host.counter()`（无关字段）、`Host.label()`（分支+try/catch 体）、新增字段初值、实例身份；失败轮后下一合法轮必须前进 |
| 长跑资源是否出现**持续性**增长 | 每 N 轮采样：堆 used/committed、Metaspace used/committed、已加载类数、**真实 loader 数**、GC 次数/停顿、每轮热更耗时、agent 表大小；判据见 §6 |

**不判**（明确边界，避免把别处的结论抄进本载体）：

- 门禁对畸形字节的分层归因（解析层 vs 入口门禁层）→ 批次 B（`tests/adversarial/reject/`，T10）。
- 布局语义/Oracle 口径本身（字段类型变更如何取值）→ 批次 C/D 与 `docs/adversarial/01-oracle-contract.md`。
- 产品侧任何修复：本批次写域只有 `tests/adversarial/soak/`，读数暴露的问题一律 REPORT，不改 `core/`。

## 2. 形态

```
soak/
├── build.sh                       # javac 编译版本载荷 + 探针（无 Gradle 任务，不碰 tests/build.gradle）
├── run.sh                         # 每场景一个 JVM + 超时看门狗 + 逐场景日志 + 汇总退出码
├── src/remold/SoakProbe.java      # package remold：走生产入口，可读 agent 内部表
├── fixtures/
│   ├── v1..v5/probe/soak/Host.java        # 版本链：V2/V3/V5 各新增 1 个实例字段，V4 只改方法体
│   ├── vdel/probe/soak/Host.java          # 不兼容载荷：删掉业务仍在读的 counter 字段 + counter() 方法
│   ├── reader/probe/soak/Reader.java      # 业务读者：真实 invokevirtual/getfield 调用点
│   └── bystander1|2/probe/soak/Bystander  # 换无关输入对照
└── README.md
```

三个**必须**遵守的形态约束（踩过坑，别改）：

1. **探针在 `package remold`，用 `-Xbootclasspath/a` 加载**：只有与 agent 同 runtime package 才能
   直接调生产入口并读 `bytecodeCache`/`AlignmentMetaStore` 等内部表。
2. **走 `RemoldAgent.processChanges(Set<Path>, Class<?>[])`（文件扫描批次入口），不要直接调
   `applyRedefinitions`**：`InitFix.transform`（新增字段初值补丁）只在批次流水线里跑；直调
   `applyRedefinitions` 时存量实例的新增字段会停在类型默认值，soak 就测错了对象（本批次实测确认）。
3. **夹具与被热更目标必须在同一个「工程根」下**：产品读者扫描只把 code source 落在**改动文件工程根**
   之下的已加载类当工程类。所以 classpath 根是 `build/work/`，每轮把新字节覆盖写到
   `build/work/probe/soak/Host.class`（就是 IDE 覆盖构建产物的形态）。把夹具拆到另一个目录会让
   `Reader` 不被扫描，"删有读者字段"会被误判成 `WAIVE_NO_READERS` 而放行（本批次实测确认）。

## 3. 轮次配方（固定种子）

`seed=20261129` 默认，`--seed` 可复现；seed 只决定畸形载荷变体与轮内抖动，**轮型序列是确定的**：

每 10 轮一个周期（`--scenario failmix` 时改为 4 轮周期、失败率 50%）：

| 位置 | 轮型 | 断言 |
|:--|:--|:--|
| 1,2,3,7,8,9 | VALID（只改方法体，写入本轮唯一 stamp） | 生产入口生效；8 个存量实例的 `stamp()`/`value()`/`counter()`/`label()` 全部等于本轮期望；Class 身份不变 |
| 5 | MALFORMED | 魔数翻转当前字节 / 截断到 6 字节 / 复用第一波 corpus 的 `A01-bad-magic`、`A04-pool-truncated`；旧版本仍可用、进程存活 |
| 6 | INCOMPATIBLE（`vdel`） | 必须被拒（`[LAYOUT-REJECT]` + 点名读者 `probe.soak.Reader`）；旧版本继续服务 |
| 0（周期末）| NOOP（字节完全相同） | 业务值不动；记录是否谎报 `HotSwap successful` |
| 第 5%/15%/25% 轮 | SCHEMA（V2/V3/V5） | 生效 + 新增字段在**存量实例**上等于新初值（`added=21`/`added2=22`/`added3=33`），后续轮不被打回 |

其他场景：`ablation-raw`（Plain JBR 消融：同样轮序列但直调 `Instrumentation.redefineClasses`，不经
Remold 流水线）、`control-notrigger`（只跑业务循环不热更）、`control-unrelated`（每轮热更
`Bystander`，Host 必须不动）、`soak-constrained-heap-50`（`-Xmx64m`）、
`soak-constrained-metaspace-50`（`-XX:MaxMetaspaceSize=64m`）。

## 4. 档位与实测耗时（本机 2 核 11G，JBR 21.0.8，`-XX:+AllowEnhancedClassRedefinition`）

| 场景 | 轮数 | 实测墙钟 | 每轮耗时 min/median/max |
|:--|--:|--:|:--|
| `soak-100`（验收档） | 100 | 25–35 s | 24 / 229 / 3395 ms |
| `soak-failmix-100` | 100 | 11 s | — |
| `control-notrigger-100` | 100 | 2 s | — |
| `control-unrelated-100` | 100 | 3 s | — |
| `ablation-raw-60` | 60 | 4 s | 48 ms median |
| `soak-constrained-heap-50` | 50 | ~12 s | — |
| `soak-constrained-metaspace-50` | 50 | ~12 s | — |
| `soak-1000`（`FULL=1`） | 1000 | **221 s** | 28 / 208 / 1876 ms |
| `soak-failmix-1000`（`FULL=1`） | 1000 | 97 s | — |

结论：1000 轮档**可行**（`soak-1000` 221 s + `soak-failmix-1000` 97 s，合计约 5.3 分钟），已纳入 `FULL=1`；100 轮档 + 全部对照约 1 分钟，适合每次改动后跑。

## 5. 读数（实测，同轮同口径；`OBS` 行原样落 `build/logs/<scenario>.log`）

### 5.1 100 轮档（`soak-100`，1000 轮档同形态，见括号）

| 指标 | min | median | max | 判据 |
|:--|--:|--:|--:|:--|
| 堆 used（GC 后） | 20.77 MB | 21.18 MB | 21.24 MB | 后 25% 均值增量 ≤ max(2×前 25%, 0.25MB)，且去预热后总量 ≤ 8 MB |
| Metaspace used | 5.86 MB | 6.46 MB | 6.82 MB | 同上（1000 轮档：6.36 / 8.92 / 10.81 MB，总量 +4.45 MB ≈ 4.4 KB/轮） |
| 已加载类数（`ClassLoadingMXBean`） | 2133 | 2343 | 2380 | 只报读数；全局类数还包含 JDK 惰性加载（`java.lang.invoke` +46、`sun.security.*` +30 等），不作硬判 |
| 真实 loader 数（排除抛弃式预测 loader） | 3 | 3 | 3 | **恒等**（增量 0 为硬判据） |
| 全部 loader 数 | 3 | 8 | 13 | 只报读数（增长全部来自 `LayoutPredictor$EphemeralClassLoader`，见 §5.3） |
| GC 次数 / 停顿 | — | — | 39 次 / 2428 ms（含 20 次采样强制 GC） | 只报读数 |
| 每轮热更耗时 | 24 ms | 229 ms | 3395 ms | min/median/max |
| 生效 / 被拒 / 静默跳过 | 70 / 20 / 7（轮） | — | — | 每轮都必须落在三类之一（1000 轮档 700 / 200 / 71） |

### 5.2 对照组（负对照必配）

| 场景 | 读数 | 说明了什么 |
|:--|:--|:--|
| `control-notrigger-100` | `stamp()` 恒 1000、`value()` 恒 1；堆/Metaspace 增量在噪声内 | 增长不来自业务读循环本身（"去触发"对照） |
| `control-unrelated-100` | 每轮热更 `Bystander`（`value()` 1→2）；Host 的 `stamp()`/`value()` 始终不动 | Host 的每轮断言不是"只要热更了就变"（"换无关输入"对照） |
| `ablation-raw-60` | `probe.soak.Host` 存活副本恒 **1**、真实 loader 恒 **2**、Metaspace 3.35→3.75 MB | 同一轮序列直调 `Instrumentation.redefineClasses` 时**不**留副本/loader：生产链路上的增长可归因于产品而非 JVM |

### 5.3 发现 1（真缺陷，已 REPORT，未修产品代码）：布局预测副本 + 抛弃式 loader 线性滞留

- 观测：`probe.soak.Host` 的**活类副本**随轮数线性增加——100 轮 1→11（10 个抛弃式副本），
  1000 轮 1→101（`classes.host.ephemeral.peak = 100`），对应 `LayoutPredictor$EphemeralClassLoader`
  同时存活 100 个；真实（非抛弃式）Host 类恒为 1，`ClassLoadingMXBean.getUnloadedClassCount()` 100 轮仅 +4。
- 归因（同机同序列的 Plain JBR 消融）：raw `redefineClasses` 60 轮后副本恒 1、loader 恒 2 →
  不是 JVM 行为，而是产品侧强引用留存（`LoadedClassIndex.byName` 以 `Class<?>` 强引用按 loader scope
  缓存，预测副本与它的抛弃式 loader 因此永不回收；`LayoutPredictor.EPHEMERAL_LOADERS` 本身是弱引用集合）。
- 影响面：业务终局**不受影响**（真实类恒 1、实例语义每轮正确、无重复迁移）；代价是每约 10 轮
  泄漏 1 个类副本 + 1 个 loader，1000 轮 Metaspace +4.45 MB。这正是覆盖矩阵 T09.4「临时 ClassLoader
  泄漏」标注 PARTIAL（"无『N 轮后确实回收』"）的实测补证。
- 处理：`run.sh` 默认以 `DEFECT layout-predictor-retention` 行显式打印并退出 0（与第一波批次 B 的
  KNOWN-DEFECT 口径一致）；`bash run.sh --strict`（或 `SoakProbe --strict`）把它升级为失败，产品修好后
  用 strict 档锁回归。

### 5.4 发现 2（可观测性缺口的实测形态）：畸形输入被静默忽略

- 观测：100 轮里 7 轮畸形输入（截断到 6 字节、第一波 corpus 的 `A01`/`A04`）**没有产生任何
  warn / 台账行**：`BatchHotswapExecutor` 对读不出类名的文件走 `error("[SKIP] No className: …")`，
  但读字节/解析阶段抛的异常落在外层 `catch (Throwable ignored)` 里，于是"这轮改过但没生效"只剩业务值不动。
- 影响面：与不变量 C1/C2 的"拒绝必须可报告（warn + 台账 + 点名输入）"冲突；不影响崩溃面（进程存活、旧版本可用）。
- 处理：soak 把它记成 `GAP silent-skip`（只打印前 3 条 + 计数 `rounds.silentSkips`），不当作本批次失败；
  归属给批次 B/T10 与 G/H 的可观测性收口。

### 5.5 边界：台账/代际断言不可达（BOUNDARY，非失败）

`RemoldAgent.processChanges` 的批次路径不写 `ChangesetLog`/`AlignmentMetaStore` 的 head（那条侧车由
文件监听 + VCS 提交流程驱动，本载体的调用形态没有对齐事务）。因此"失败轮不改 head/seq、代际只前进"
只能落到**业务终局等价物**：每轮 `stamp()` 必须等于本轮期望值、失败轮 `stamp()` 必须不动、下一合法轮
必须前进。探针仍每次采样尝试读取 `AlignmentMetaStore.INSTANCE.head(...)`/`ChangesetLog.INSTANCE.head(...)`，
一旦上游把 head 写入口暴露给该路径，读数会自动出现（`ledger.available = 1`），断言无需改动。

## 6. 判据（阈值与来源）

- **硬判据（失败即退出 1）**：
  1. 每轮业务终局（§3 表）；任一实例值/身份/新增字段初值不符 → FAIL。
  2. 每次 VALID/SCHEMA 轮必须真的生效（`stamp()` 前进），每次 INCOMPATIBLE 轮必须被拒且旧版本可用。
  3. 业务线程 2 个，全程不停不重启；读到的值必须落在"本轮窗口"内（窗口 = {旧 stamp, 新 stamp}，
     轮结束后收紧为新 stamp）；出现窗口外读数或异常 → FAIL。
  4. 真实（非抛弃式）`probe.soak.Host` 类数峰值 ≤ 2（实测恒 1；上限留 1 给夹具辅助类惰性加载）。
  5. 真实 loader 数增量必须为 0。
  6. 堆/Metaspace/agent 表（`bytecodeCache` ≤ +4、ledger 计数与 blob 预算）：后 25% 采样均值增量
     ≤ max(2×前 25% 均值增量, 噪声下限)，且**去预热**（跳过前 10% 采样）后的总量不超过本文档登记的绝对上限。
- **软判据（REPORT，不阻断验收）**：§5.3 的抛弃式副本/loader 线性滞留（`--strict` 升级为硬判据）、
  §5.4 的静默跳过、§5.5 的台账不可达。
- 阈值来源：全部取本轮同口径实测 + 余量（Metaspace 绝对上限 8 MB 对实测 0.99 MB；堆 8 MB 对 0.56 MB），
  **不做跨批次/跨机器拼接**；绝对上限在 §5.1 表中与实测值并列登记，便于评审。

## 7. 复现与排障

```bash
# 单场景 / 换种子 / 打开 strict 档
bash tests/adversarial/soak/run.sh --only soak-100 --rounds 100 --seed 12345 --strict
# 只跑探针（不经 run.sh 汇总）
JBR_HOME=/opt/idea/jbr bash tests/adversarial/soak/build.sh
JBR_HOME=/opt/idea/jbr/../jbr/bin/java -XX:+AllowEnhancedClassRedefinition \
  -javaagent:core/build/libs/remold-agent.jar -Dremold.path.libtool=$PWD/core/libs/libtoolaarch64.so \
  -Xbootclasspath/a:tests/adversarial/soak/build/probe -cp tests/adversarial/soak/build/work \
  remold.SoakProbe --scenario soak --rounds 100 --fixtures tests/adversarial/soak/build/payloads \
  --work tests/adversarial/soak/build/work
```

- 现场：`build/logs/<scenario>.log`（整场景）、`build/logs/gc-<scenario>.log`（`-Xlog:gc`）、
  `build/work/logs/round-<NNNNN>-<kind>.log`（**每轮**的 agent 决策日志：`[LAYOUT-READERS]`、
  `[LAYOUT-REJECT]`、`[HOTSWAP-SUMMARY]`、`HotSwap successful`）、`build/logs/hs_<scenario>.log`（若有崩溃）。
- 失败即停：某轮断言失败时探针打印 `PROBLEMS` 明细并停止后续轮，现场留在上述文件里。
- 环境：`JBR_HOME`（默认 `/opt/idea/jbr`）、`SOAK_AGENT_JAR`（默认 `core/build/libs/remold-agent.jar`，
  缺失时 `run.sh` 用仓库本地 Gradle home 构建 `:core:shadowJar`）、`WATCHDOG`（默认 600 s/场景）。
- 纪律：soak 是长跑测速任务，**不要**与全量 `:tests:test` 或其他探针并发跑；单轮单 JVM。

## 8. 证据链

- 战役：`battle-20261129143301-13fa` 批次 J；分支 `agent/batch-j-20261129143301-13fa`。
- 验收命令：`JBR_HOME=/opt/idea/jbr bash tests/adversarial/soak/run.sh` → 退出码与读数见战役证据台账
  （`battle_probe`，label `accept-soak-run-sh`），原始日志在 `.battle/campaigns/…/evidence/logs/`。
- 本文件只登记**读数与判据**；实现状态与风险归口见 [`docs/status.md`](../../../docs/status.md)，
  覆盖矩阵见 [`docs/adversarial/00-coverage-map.md`](../../../docs/adversarial/00-coverage-map.md)，
  缺口台账见 [`docs/adversarial/02-gap-backlog.md`](../../../docs/adversarial/02-gap-backlog.md)（#9、#10、#20）。
