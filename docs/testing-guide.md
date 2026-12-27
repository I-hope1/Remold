# Remold 测试、探针与变异检查手册 (Testing & Probe Guide)

> **文档类型**：索引（探针任务命令、前提条件与变异检查清单；实现状态以 [`docs/status.md`](status.md) 为准）

核心测试铁律与不变量定义在 [`AGENTS.md`](../AGENTS.md) §6；本文件索引按改动域触发的专项探针、基准与变异检查要求。

## 1. 常驻门禁与核心套件

日常快检用 `./gradlew check`。第二档 `./gradlew e2eProbe` 包含 InitFix 差分 Oracle、Mixin 和 Kotlin class 模式等独立 JVM 探针。`./gradlew fullCheck`（或 `./gradlew check -Pfull`）合跑前两档。第三档 `./gradlew dcevmProbeSuite` 需要 JBR，按需单跑。

| 任务 | 默认 `check` 包含 | 用途与注意点 |
|:--|:--:|:--|
| `./gradlew :tests:initFixOracle` | 否（由 `e2eProbe` 引入） | InitFix 差分 Oracle（纯 JVM，零框架依赖）。Kotlin `ktfixV1`/`ktfixV2` 目录通过 `-Dremold.ktfix.v1/v2` 传入，**绝不能**进入任何 classpath。迭代期先单跑它，收尾跑 `./gradlew check` |
| `./gradlew :tests:test` | 是 | 标准 JUnit 套件（含多版本 javac 现编夹具，入口用 `-Dhstest.javac8/11/17/21/25`）。测试数下限由 `tests/build.gradle` 的 `hstestMinTests` + `verifyTestCount` 守卫（总数 ≥ 基线且 `skipped == 0`） |
| `./gradlew :tests:verifyDocStatusMarkers` | 是 | 检查 `docs/{initfix,topology,offset,ecosystem}` 与各模块 `*/src` 无违规状态标记 |
| `./gradlew :tests:verifyStatusSingleSource` | 是 | 检查 `docs/**` 文档类型横幅与单一真相源边界（主源码不得出现交付状态散文） |
| `./gradlew :tests:verifyLogLanguage` | 是 | 检查主源码字符串字面量无 CJK/全角标点 |
| `./gradlew :tests:rejectCorpusJvm` | 是 | T10 拒绝语料的**纯 JVM 组**（A–F + CTRL，不依赖增强 VM）常驻 PR 门：**分层设计**——`check` 默认只跑四条代表形态，每条对应一类独立失败原因（`B01-illegal-opcode` → 指令流 0xCB；`B03-stackmap-inconsistent` → StackMapTable 结构；`B08-legacy-class-major` → class major < 50），加负向对照 `CTRL-valid-v2`（必须照常生效）；本机约 **9 s**。全量 45 条是 runner + 数据表的覆盖，走 nightly / `ci:adversarial` label，或本地 `-PrejectCorpusFull=true`（语料阶段约 **33 s**）。判定仍由 `tests/adversarial/reject/run.sh` 给出（`--skip-jbr --once`），G 组与 soak/concurrency/matrix 不在本门 |
| 语料/运行时校准守卫 | 是（隐式） | `rejectCorpusJvm` 内部先过 `corpus/calibration.json`：语料字节绑定 `javacMajor`、期望判定绑定 `runtimeMajor`，**主号不符立即失败**（`corpus calibration drift: ...`）；`--allow-runtime-drift` 只作显式逃离阀并在汇总行打标记，同主号不同构建只打 `note:`。重新校准 = `--update-corpus` + review diff + 更新 `calibration.json`。细则见 `tests/adversarial/reject/README.md` §3.2 |
| `.github/workflows/ci.yml` | CI | `setup-java` 8/11/17/21 + runner 25（`hstest.requireJdks=true`）+ `test-dcevm`（JBR 21 跑 `liveDcevmTest`）+ `p05-probe`（JBR 17/21）+ `build-native`（`scripts/build-native.sh all-parallel`：6 个目标并行，zig 工具链与编译缓存分别缓存） |

## 2. 按改动域触发的专项探针与变异检查

以下探针多数需要 DCEVM（`-Pp05.jbr=<DCEVM JDK 目录>` 或环境变量 `JBR_HOME`）或真实模组容器，默认**不挂 `check`**，改动对应机制时必须按表运行：

| 改动域 | 必跑命令 / 探针路径 | 必须执行的变异检查 / 关键约束 |
|:--|:--|:--|
| L1 存量初值重放 | `:tests:initFixOracle` + `InitializerReplayTest` + `./gradlew :tests:doubleBraceProbe`（需 DCEVM） | 白名单放宽必须使非白名单用例变红；expected-CAS 改 `KIND_FORCE` 必须使"运行期改过值"用例变红 |
| A 档 Kotlin `apply` 重放 | `:tests:test --tests ApplyInitializerReplayTest` + `./gradlew :tests:kotlinApplyProbe -Pp05.jbr=<jbr>` + `:tests:doubleBraceProbe` | 白名单放宽必须使非白名单用例变红；expected-CAS 改 `KIND_FORCE` 必须使"运行期改值"用例变红 |
| P0.5 前置微验证 | `./gradlew :tests:p05Probe -Pp05.jbr=<jbr>` | 刻意用最小 agent `P05Agent`（绕开 `LayoutGate`/`InitFix`）实测 JVM 原语行为 |
| 缓存预热顺序 | `./gradlew :tests:cacheWarmingProbe`（只需 `-javaagent`） | 改动 transformer 顺序或 `canRetransform` 后必跑：实测 `false` 组先于 `true` 组执行，且缓存写入发生在对齐/织入之后 |
| Forge ClassInfo 同步 | `tests/fabric-mixin-probe/forge-classinfo/`（`bash run-forge-classinfo.sh`，Windows 用 `verify-evidence.cmd`） | 改动 `ForgeClassInfoSync` / `ForgeMixinHotSwap.reload` 时序前必跑 |
| NeoForge Mixin 热更 | `tests/neoforge-mixin-probe/`（Windows 用 `verify-evidence.cmd`） | 改动 `ClassInfoMemberSync` / `ForgeMixinHotSwap.reload` 时序或 NeoForge 识别逻辑前必跑 |
| InitFix 初值不可提取的整类拒绝 | `./gradlew :tests:initFixUnexpressibleProbe -Pp05.jbr=<jbr>`（需 DCEVM） | 改 `InitFixSliceExtractor` 白名单、`InitFix.UNEXPRESSIBLE_INIT_PREFIX` 判定或批次门拒绝路径后必跑：R1 要求 `[INITFIX-REFUSE]` + `INITFIX-UNEXPRESSIBLE-INIT` + 存量实例留在旧版本 + 无 `HotSwap successful`；R2 对照要求常量初值与无初值字段照常生效（拒绝不得一刀切） |
| 遮蔽新增字段初值 | `./gradlew :tests:shadowFieldProbe -Pp05.jbr=<JBR 路径>`（需 DCEVM） | 改动 `InitFix` 的遮蔽检测、T0 例外或 `KIND_CONDITIONAL_ANCESTOR` 后必跑：三层夹具断言 `leaf.x=300`、`leaf.lx=540`、`anon.lx=540`，T0 组 `x=0`，private 组 `sub.x=200`；上游 relayout 污染不在此探针断言范围内（见 `docs/runtime/05-jbr-dcevm-shadowed-field-slot-pollution.md`） |
| 读者扫描成本 | `./gradlew :tests:readerScanProbe`（需 `-javaagent`，无需 DCEVM） | 改动 `RemovedMemberReaders.refs` 后必跑：断言常量池扫描是方法体精扫超集，且缓存开/关结果一致 |
| 派生数据缓存（PR2） | `./gradlew :tests:test --tests DerivedDataEquivalenceTest` + `./gradlew :tests:derivedDataBench` | 缓存键去掉任一维度（方法/blob）必须使 `DerivedDataEquivalenceTest` 变红；benchmark 同轮逐轮交替报 min/median/max |
| 构建完成 marker | `./gradlew :tests:buildTriggerProbe`（`-Pp05.jbr=<jbr>` 可选） | 7 项变异：去 sticky latch、后续 marker 重扫、关陈旧/未来校验、关 mtime 过滤、空扫描仍置 due、去 `classes.doLast` 接线、`buildTrigger=false` 仍注入 |
| 两阶段 Redefine 编排 | `./gradlew :tests:twoPhaseProbe -Pp05.jbr=<jbr>` + `tests/static-rewrite-probe/`（`build.sh` / `run.sh`） | 改动 `applyTwoPhase` / `redefineStageA` / `requiresTwoPhase` / `buildWithLiveConstructors` 前先跑：50k 实例 + 并发读，开两阶段 0 NPE、关两阶段稳定 NPE |
| 偏移稳定性与漂移 | `./gradlew :tests:offsetStabilityProbe -Pp05.jbr=<jbr>` | 实测单类布局、父类漂移、Updater 破坏与 C2 逆优化 |
| Lambda 对齐压力与捕获桥 | `LambdaAlignTortureTest`、`LambdaBridgeAlignTest`、`:tests:lambdaBridgeProbe -Pp05.jbr=<jbr>` | 前插/删除/重排与捕获桥运行时失败形态 |
| 批次堆扫描生命周期 | `BatchScanLocalRefLifetimeTest`、`BatchHeapScanEquivalenceTest`、`BatchLivenessPrefetchTest`、`:tests:initFixBatchScanProbe` | 必须守住 `GetObjectsWithTags` 局部帧弹出 UAF 与 `K` 次→`1` 次遍历计数 |
| 值类型 `new` 初值重放 E2E | `bash tests/value-replay-probe/build.sh`（`JAR_TOOL=/home/ubuntu/.jdks/ms-25.0.4.1/bin/jar`）→ `bash tests/value-replay-probe/run.sh`；`JBR_HOME`（默认 `/opt/idea/jbr`）、`JBR25_HOME`（默认 `/home/ubuntu/deopt-study/jbr/ext25`） | 真实 `Instrumentation.redefineClasses` + 生产 `InitFix.transform/afterRedefine`；5 场景（instance/skip/off/static/static-plain）× 2 套 enhanced JBR；验证 C2 编译顺序（`-Xlog:jit+compilation` 的 reader 编译行先于写入）、两实例独立 new 身份、运行期改值 skip、Stage C deopt 前后 4→12、plain JBR A4 拒绝。**频率**：手动脚本，不挂 `check`；触及 value replay 的 PR 与发版前必跑，建议 nightly 固定跑一次。**平台**：仅 Linux + JBR 21/25 已验证 |
| 代际 VCS 与台账（PR1/PR3/B2） | `:tests:vcsPackProbe`、`:tests:vcsTwoPhaseProbe`、`:tests:vcsRevertProbe`、`:tests:vcsRevertSyncProbe`、`:tests:vcsA14Probe`、`:tests:vcsLedgerGcProbe` | 含真实 DCEVM 回退与 GC/堆占用基线读数 |
| Custom Migration（用户自定义存量迁移） | `:tests:test --tests CustomMigrationContractTest` + `:tests:migrationFunctionOracleProbe` + `:tests:accountMigrationInvariantProbe` + `:tests:migrationJitAndObsoleteProbe` + `:tests:adversarialCompositeMigrationProbe` + `:tests:adversarialHardeningProbe` + `:tests:productionMigrationIntegrationProbe` + `:tests:batchWatcherMigrationProbe` + `:tests:migrationMdoStressProbe`（均需 `-Pp05.jbr=<jbr21|jbr25>`；加 `-Pprod.compactHeaders=true` 测 JBR 25 `-XX:+UseCompactObjectHeaders` 预拒） | 覆盖 Stage A/B/C 两阶段、非幂等恢复 3 态提交（`CM-X21..X32`）、跨 ClassLoader 预拒与全局熔断、同类 `InitFix` 字段让渡、真实 `RemovedMemberReaders`、`FileWatcherService` 多类批次落盘及 6 轮 C2/MDO 压测（核心 4 项及 JBR 25 compact-headers 预拒挂入 `.github/workflows/ci.yml` 的 `p05-probe`） |

## 3. 日志与耗时统计口径约定

- 耗时类探针固定报 **min / median / max** 三数；结论须同时对 min 与 median 成立（否则标「口径敏感」），不得事后挑统计量。
- 探针日志默认输出到 `build/p05/`（带 `-Xlog:safepoint` `uptimenanos`、`-Xlog:gc*`、`-Xlog:jit+compilation=debug`）：引用 safepoint 时间戳时基准取**窗口开始**（`时间戳 − Total`）；unified logging 有缓冲，分析须在进程结束后进行。
- `float`/`double` 条件 CAS 修改后必须在真实 JDK 8 上补充验证（`initFixOracle` 运行在 JDK 25，区分不出 `compareAndSetInt/Long` raw-bits 与错误探针的差异）。

## 4. 对抗探针的 CI 通道（nightly / 手动 / PR label）

对抗探针（`reject --strict` / `soak --strict` / `concurrency` / `runtime-matrix`）**不挂在日常 PR 门禁**：
它们昂贵且需要 JBR。它们由 `.github/workflows/ci.yml` 的 `adversarial` job 承载，job 级 `if` 只放行
三条通道，接线契约（环境变量、门控、artifact、边界）见
[`docs/adversarial/03-ci-wiring.md`](adversarial/03-ci-wiring.md)。

| 通道 | 触发 | soak 档 |
|:--|:--|:--|
| nightly | `schedule: '0 18 * * *'` | 1000 轮 |
| 手动 | `workflow_dispatch`（输入 `full_soak`） | 默认 100 轮，`full_soak=true` 时 1000 轮 |
| PR 保险 | PR **带着** `ci:adversarial` 标签（读 PR 标签数组；标签是持久要求，后续每次推送都跑） | 默认 100 轮 |

日常 PR 不受影响靠守卫而非"不派发"：`pull_request.types` 含 `labeled`（否则贴标签不派发 workflow），
但常规 job 带 `if: github.event.label.name == ''`，只有**纯标签事件**才跳过矩阵；`synchronize`（包括已带标签
PR 的推送）上该字段为空，矩阵照常跑。标签语义与真值表见
[`docs/testing/ci-merge-gate.md`](ci-merge-gate.md) §4.1，接线细节见
[`docs/adversarial/03-ci-wiring.md`](adversarial/03-ci-wiring.md) §1–§2。

本地等价复现（runner 外，用全局 Gradle 默认配置）：

```bash
# PR 常驻门（纯 JVM 组，同 :tests:check 里那条）：默认四条代表形态，-PrejectCorpusFull=true 跑全 45 条
./gradlew :tests:rejectCorpusJvm
# nightly / label 通道：完整语料（含需要增强 JBR 的 G 组）+ soak / concurrency / runtime-matrix
JBR_HOME=/opt/idea/jbr bash tests/adversarial/reject/run.sh --strict
JBR_HOME=/opt/idea/jbr bash tests/adversarial/soak/run.sh --strict      # FULL=1 开 1000 轮档
JBR_HOME=/opt/idea/jbr bash tests/adversarial/concurrency/run.sh
JBR_HOME=/opt/idea/jbr bash tests/adversarial/serialization-triage/run.sh --strict  # 序列化 HAZARD 的三方归因
SERIAL_TRIAGE_REPEAT=2 JBR_HOME=/opt/idea/jbr bash tests/adversarial/serialization-triage/run.sh --strict  # 复现稳定性（同场景两跑，判定须一致）
JBR_HOME=/opt/idea/jbr JBR25_HOME=<jbr25> bash tests/adversarial/runtime-matrix/run.sh
```

探针一律按退出码与业务终局判红（C1：拒绝必须可报告），CI 不 grep 日志当判据；失败现场由
`adversarial-logs` artifact 保留。

**序列化归因探针**：`tests/adversarial/serialization-triage` 用 raw-JBR（裸 `redefineClasses`）与 Remold
两路跑同一份夹具，把 `serialization-old-ois` 的 HAZARD 归因到 JDK 序列化层 / JBR / Remold 三者之一；
成因与八问读数见 [`docs/serialization/01-ph-x08-phase0-triage.md`](serialization/01-ph-x08-phase0-triage.md)，
探针自身的场景与判据见 `tests/adversarial/serialization-triage/README.md`。`--strict` 下 `HAZARD` 行是
`MATCHED` 而不是"绿"，汇总行单独打印 `hazards=N`——不要把它读成通过。

**常驻与 nightly 的分工**：`rejectCorpusJvm`（A–F + CTRL，纯 JVM）进 `:tests:check`，每次 PR 都在
Test Matrix 腿上跑，直接拦 0xCB / major<50 / StackMapTable 三类回归；G 组（增强 JBR 崩机回归）、
完整语料 `--strict`、soak / concurrency / runtime-matrix 仍只在 nightly 与 `ci:adversarial` label 通道跑
（见 [`docs/adversarial/03-ci-wiring.md`](adversarial/03-ci-wiring.md)）。
