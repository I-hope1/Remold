# Remold 对抗测试体系 · 程序纲目（战役 battle-20261129133653-1ed8）

> **文档类型**：审计记录（本轮对抗测试战役的纲目与批次契约；实现状态以 [`docs/status.md`](../status.md) 为准）

本文件把人类给定的「Remold JVM 热更系统极限对抗测试方案」（12 域 / 约 100 场景）收敛成可执行的
工程契约：机制事实、判定等级、批次分工、探针形态与证据要求。**它不登记实现状态**——已落地/未落地
一律以 [`docs/status.md`](../status.md) 与战役战报为准。

## 1. 判定等级（替代「热更成功率」）

| 等级 | 定义 | 处置 |
|:--|:--|:--|
| PASS | 行为正确且状态一致（值 / 引用身份 / 行为 / 运行时一致性四类 Oracle 全过） | 通过 |
| REJECT | 系统**正确拒绝**不支持的变更，且拒绝后运行环境无副作用、旧版本继续可用 | 通过（不等同 FAIL） |
| FAIL | 出现异常、状态不一致、静默数据错误、半完成状态 | 阻断 |
| CRASH | JVM 崩溃 / 致命错误 / 不可恢复损坏 | 最高级阻断 |

**核心指标**（验收目标，不是对当前实现的判断）：非法输入导致 JVM 崩溃 = 0；静默数据损坏 = 0；
未检测到的部分提交 = 0；不兼容变更误判成功 = 0；已确认缺陷回归 = 0；固定种子下可复现率 = 100%。

## 2. 机制事实（探针设计的前提，写探针前必须核对源码）

以下为当前 `main@fcbc465` 的机制边界，探针断言必须建立在这些事实上；若源码与本表冲突，
**以源码为准并在探针注释里点名差异**：

1. **重定义不迁移存量对象**：`Instrumentation.redefineClasses`（DCEVM/JBR 增强模式）为已存在实例
   重新布局，新增实例字段在存量实例上是默认值，由 InitFix 补写初值；旧值不搬移。
2. **实例字段类型变更默认放行**（`8263b13`）：存量实例上该字段按**新构造器初值重置**，旧值不迁移；
   无法提取初值切片时拒绝（`LAYOUT-REINIT` / `LAYOUT-REJECT`）。
3. **新增/删除字段**：新增走 InitFix；删除走 `RemovedMemberReaders` + `decideLayout`（判据「批次外读者为空」，
   静态字段无 liveness 兜底，扫描未完成一律拒绝）。
4. **方法删除**：只阻断 `NoSuchMethodError` / `AbstractMethodError`，合法回退祖先实现放行。
5. **`<clinit>` 不重跑**：枚举常量集合变化（`ENUM_CONSTANT_SET_CHANGED`）被拒绝；`$VALUES`/`$SwitchMap$`
   不会自动重建（证据 [`docs/runtime/04-enum-constant-append-infeasibility.md`](../runtime/04-enum-constant-append-infeasibility.md)）。
6. **两阶段 Redefine**：StageA 骨架 + StageC 定稿，`applyTwoPhase` 用于并发可见性（50k 实例 + 并发读实测）。
7. **安全门**：`LayoutGate` / 匿名类拓扑对齐 / 枚举顺序门 / 读者扫描 / 入口合法性门禁（魔数、常量池、
   `major`、类名、ASM 全结构）都在 redefine 入口拒绝非法输入。
8. **JBR 遮蔽字段槽位污染是上游行为**（[`docs/runtime/05-jbr-dcevm-shadowed-field-slot-pollution.md`](../runtime/05-jbr-dcevm-shadowed-field-slot-pollution.md)）：
   同名遮蔽 + 新增字段的存量实例父槽被改写，测量时必须与 Remold 行为区分，不能记成 Remold 缺陷。

## 3. 批次分工与写域（互不相交）

| 批次 | 域 | 交付物写域 | 形态 |
|:--|:--|:--|:--|
| A | T01–T12 覆盖矩阵、机制边界、四类 Oracle 契约 | `docs/adversarial/` | 只读审计 + 文档 |
| B | T10 恶意输入（6 类 corpus）拒绝不污染 | `tests/adversarial/reject/`、`tests/src/remold/adversarial/`、`tests/build.gradle` | 纯 JVM 子进程隔离探针 + JUnit |
| C | T02 存量实例语义与对象图 Oracle | `tests/adversarial/objectgraph/` | DCEVM/JBR 独立 JVM 探针 + shell 载体 |
| D | T04/T06 运行时缓存与旧调用路径 | `tests/adversarial/runtimecache/` | DCEVM/JBR 独立 JVM 探针 + shell 载体 |
| E | T03 并发热更 + GC 压力与停顿协议 | `tests/adversarial/concurrency/` | DCEVM/JBR 独立 JVM 探针 |
| F | T11 连续热更 soak + 资源读数 | `tests/adversarial/soak/` | DCEVM/JBR 独立 JVM 探针 |

**共享面纪律**：`tests/build.gradle` 属批次 B 独占；其余批次只交付 `tests/adversarial/<域>/` 下的
`build.sh` / `run.sh` / `src/` / `README.md`，**不注册 Gradle 任务**（合流后再由 Lead 决定是否接线）。

## 4. 探针形态约定（所有批次统一）

1. **独立 JVM 隔离**：任何可能崩溃 / 不可回滚 / 触发 redefinition 的场景都在子进程里跑，
   一个场景一个 JVM（或一个子进程内只做一次不可逆操作），由 `run.sh` 汇总退出码。
2. **固定种子**：随机场景必须打印 `seed=<n>` 到 stdout，并支持 `--seed` 复现；失败现场落
   `<域>/build/logs/<scenario>-<seed>.log` + `hs_err`/`jfr` 如有。
3. **业务终局 Oracle**：判定只认「值 / 引用身份（`==` 与 `assertSame`）/ 业务行为返回值 / 运行时一致性
   （`Class` 身份、反射缓存、`values()` 内容）」；禁止 `assertDoesNotThrow` 或日志行作为通过依据。
4. **负对照必配**（不变量 B2）：每个 PASS 断言至少一个「去触发」对照（不执行热更 / 去掉触发动作必红）
   与一个「换无关输入」对照（同形态但语义无关的变更不得产生同样断言）；无对照的用例不计入覆盖。
5. **REJECT 也必须有终局断言**：拒绝后旧版本实例仍可正确读写、无残留临时数据、可安全重试。

## 5. 环境事实

- 本机 JDK 8/11/17/21/25：`/home/ubuntu/.jdks/`；Gradle 用 JDK 25 启动。
- DCEVM/JBR（增强重定义）：`/opt/idea/jbr`（21.0.8）、`/home/ubuntu/deopt-study/jbr/{ext,ext25}`；
  探针用 `JBR_HOME` 或 `-Pp05.jbr=` 指定。**纯 JVM 场景不得依赖这些路径**。
- 重资产节奏：本机 2 核 11G，`./gradlew :tests:test` 约 3 分钟（2m43s 实测）；探针严禁与全量测试并发跑。
- 既有可复用夹具/探针入口见 [`docs/testing-guide.md`](../testing-guide.md) 与 `tests/build.gradle`。

## 6. 证据要求（每个批次）

- `battle_probe` 记录真实退出码 / stdout-stderr 哈希 / git HEAD；失败如实记录。
- 修复产品代码的批次必须 `battle_mutation`（本战役各批次默认只加测试与文档，`require_mutation=false`；
  若确需改产品代码，必须在战报 `accepted_debt` 里补变异检查或说明原因）。
- 战报缺口不许掩盖：存活变异、未覆盖场景、依赖上游/环境的读数一律显式登记。
