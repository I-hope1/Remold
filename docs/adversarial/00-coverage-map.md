# Remold 对抗测试体系 · T01–T12 覆盖矩阵与机制边界

> **文档类型**：审计记录（本轮对既有测试/探针/文档的只读覆盖审计；实现状态以 [`docs/status.md`](../status.md) 为准）

本文件是批次 A 的交付物：把「12 域对抗测试方案」收敛成**逐场景判定 + 可点开的证据路径 + 门禁归属**，
并给出支撑这些判定的机制边界。它只做**覆盖审计**，不判实现正确性（实现正确性只由 [`docs/status.md`](../status.md) 登记）。
与它配套的两份文件：四类 Oracle 施工图 [`01-oracle-contract.md`](01-oracle-contract.md)、
缺口台账 [`02-gap-backlog.md`](02-gap-backlog.md)。

**审计基线与范围**：worktree `agent/batch-a-20261129133653-1ed8`，基线 `d5f4707`（父 `fcbc465`）。
本文件逐行核对过的对象：`tests/build.gradle` 的接线、`.github/workflows/ci.yml` 的 job 定义、
`core/src/remold/` 中被引用的机制源码、`tests/src/` 中被引用的测试/探针源码、被引用的 `docs/` 读数。
**未逐行审计的对象在 §6 显式列出**；未读到的场景一律标 `未审计`，不按文件名推断通过。

---

## 0. 结构性事实：什么样的证据才算「回归保护」

这一节是本矩阵的读法前提。**不区分下面两档就会把手动读数当成回归门禁**。

| # | 事实 | 证据（已观测） |
|:--:|:--|:--|
| F1 | `check` = `test`（JUnit 1249 项，`hstestMinTests` 下限 + `skipped==0`）+ `verifyTestCount` + `metadataDriftWarnProbe` + `verifyDocStatusMarkers` / `verifyStatusSingleSource` / `verifyLogLanguage` | `tests/build.gradle:1912-1920`；基线数 `tests/build.gradle:329` |
| F2 | 全部 JUnit 在**标准 HotSpot** 上跑：`test` 任务硬编码 `-XX:+IgnoreUnrecognizedVMOptions -XX:+AllowEnhancedClassRedefinition`，标准 JVM 上后者只是被忽略的名义参数，`isEnhancedHotswapEnabled()` 按**真实 VM option** 判为 false | `tests/build.gradle:274-276`；该口径由 `tests/src/EnhancedHotswapGateTest.java:96-108` 锁住（"capability must follow the actual VM option value, not the argument text"） |
| F3 | 因此**依赖增强重定义（schema 变化）的断言只能来自 JavaExec 探针**，而探针默认不进 `check` | F2 + 下表 |
| F4 | `e2eProbe`（第 2 档）= `mixinProbe` / `initFixOracle` / `ghostProbe` / `concurrencyAssert` / `fingerprintAssert` / `kotlinClassModeProbe`；`fullCheck = check + e2eProbe`，这是 CI 主测试 job 跑的东西 | `tests/build.gradle:1923-1939`、`:1955-1962`；`.github/workflows/ci.yml` 的 `test` job |
| F5 | `probeAll`（50+ 探针）**不挂** `check`/`fullCheck`/CI，只能手动跑 | `tests/build.gradle:2089-2145`（对照 `:1955-1962`） |
| F6 | CI 真正跑在 DCEVM 上的入口只有 5 个：`liveDcevmTest` / `vcsPackProbe` / `vcsTwoPhaseProbe`（`test-dcevm`，JBR 21）+ `p05Probe` / `twoPhaseProbe`（`p05-probe`，JBR 17/21/25） | `.github/workflows/ci.yml` 的 `test-dcevm` 与 `p05-probe` job；`docs/testing-guide.md` §1 |

**矩阵的「接线」列取值**：`check` / `e2e` / `CI` = 门禁内（改坏会变红）；`手动` = 只有手动跑才存在该证据；
`脚本` = 独立 shell 载体手动跑；`无` = 不存在证据。**`手动` 行的绿灯不代表有回归保护**——这是 §0 的全部结论。

> **本批次的取证限制**：Lead 限定批次 A 只跑两条文档守卫命令，不跑 JUnit / DCEVM 探针。
> 因此下表中所有 `手动` 行都是**静态阅读判定**（读了源码断言 + 任务接线），**没有本轮新退出码**。

---

## 1. 判定词

| 判定 | 含义 |
|:--|:--|
| `COVERED` | 仓内存在会真实运行该形态的测试/探针，且我读到的断言落在**业务可观测终局**（值 / 引用身份 / 行为返回 / 运行时一致性） |
| `PARTIAL` | 有证据但不完整：只断代理信号（报告/日志/标志/调用成功）、只覆盖一种变体、只在单元装配下成立，或**只在手动探针里存在** |
| `REJECT-BY-DESIGN` | 该形态已被架构判据显式拒绝或判定不可闭环（附决策/实测读数），且拒绝本身有断言 |
| `GAP` | 真实未覆盖：仓内找不到运行该形态的用例（或只有打桩用途的同名 API 调用） |
| `未审计` | 存在疑似载体但我没有逐行读到断言；不计入通过 |

判定只对「覆盖」负责。例：`PARTIAL` 不等于实现有缺陷，只表示**改坏它不会有测试变红**。

---

## 2. 域清单（战役口径）

> **来源说明（必读）**：原始方案文本不在仓库内（`grep -r "T01\|极限对抗"` 与 `find -name "*对抗*"` 全仓 0 命中）。
> 域编号来自战役批次分工与侦察报告；`T03`/`T04`/`T06`/`T09`/`T10`/`T11`/`T12` 的名称与场景由侦察报告
> （`build/recon/recon-runtime.md`，本机只读产物）与批次标题对齐；`T01`/`T05`/`T07`/`T08` 的名称是**按批次边界重建**的，
> 需 Lead 复核后再固化。场景行粒度也可能与原方案不一致（合并了同类项，未漏域）。

| 域 | 名称（重建） | 归属批次 | 本轮性质 |
|:--:|:--|:--|:--|
| T01 | 基线正确性：方法体生效 / 类身份 / 幂等 / no-op | —（既有基线） | 审计 |
| T02 | 存量实例语义与对象图（新增 / 类型变更 / 删除 / 遮蔽 / 共享与循环 / 多轮） | C | 审计 + 补探针 |
| T03 | 并发热更与线程安全 | E | 审计 + 补探针 |
| T04 | JVM 缓存与运行时一致性 | D | 审计 + 补探针 |
| T05 | 方法结构与分派变更 | —（本轮批次未含） | 审计 |
| T06 | 反射与动态调用（lambda / indy / Proxy / MH） | D | 审计 + 补探针 |
| T07 | 字段布局与安全门（LayoutGate / 枚举门 / record / 漂移） | —（既有门禁） | 审计 |
| T08 | 匿名类与 Lambda 拓扑对齐 | —（既有机制） | 审计 |
| T09 | GC 与内存压力 | E | 审计 + 补探针 |
| T10 | 恶意输入与字节码 Fuzzing | B | 审计 + 补探针 |
| T11 | 长时间与连续热更 | F | 审计 + 补探针 |
| T12 | JDK 与环境兼容性 | F（环境矩阵部分待 Lead 分派） | 审计 |

---

## 3. 逐域矩阵

### T01 基线正确性

| 场景 | 判定 | 接线 | 证据 | 一句话说明 |
|:--|:--|:--|:--|:--|
| T01.1 方法体变更后业务行为生效 | COVERED | 手动 | `tests/src/AddFieldReloadProbe.java:81` | 三轮序列末轮断言 lambda 体 `v4:L4` 在效（业务串终值） |
| T01.2 存量实例执行新方法体 | COVERED | CI | `tests/src/LiveDcevmTest.java:392-397` | 旧 Save/Delete 实例读回 `SAVE_V2:…` 且捕获字段保持；`test-dcevm` job 真跑 |
| T01.3 重定义后 `Class` 对象/静态槽身份 | PARTIAL | 手动 | `tests/src/ClassIdentityProbe.java:89`、`:142-150` | 主体是 `obs(...)` 读数打印；唯一断言是 "redefine 返回 true"（代理信号，A2 视角不足） |
| T01.4 `<clinit>` 不重跑（普通静态初始化） | PARTIAL | 无 | `docs/runtime/04-enum-constant-append-infeasibility.md` | 结论来自枚举追加实测，无通用静态字段/静态块的独立断言 |
| T01.5 仅调试信息/行号差异不应触发补丁 | PARTIAL | check | `tests/src/LineNumberDifferentialTest.java` | 载体存在，断言未逐行审计 |
| T01.6 字节完全相同 → no-op | PARTIAL | 脚本 | `tests/src/IdTest.java`、`ForceIdemTest.java`；`tests/src/remold/mixin/MixinInnerClassHotSwapTest.java`（同字节短路） | 前两者脚本式打印判定，未形成可击杀断言 |
| T01.7 同变更重放幂等（无累积副作用） | PARTIAL | check | `tests/src/remold/RedefineSummaryTest.java`（`applied==0` 禁成功行）+ `fingerprintDiskHashProbe` | 断言在汇总行/指纹，不是业务值终局 |
| T01.8 语义等价重编译后旧实例与新实例同行为 | GAP | 无 | — | 无「同一逻辑两版字节」的行为等价用例 |
| T01.9 入口二进制名一致性 | REJECT-BY-DESIGN | check | `tests/src/remold/RedefineEntryGateTest.java:104` | 名不符 → 拒绝且**绝不调用** `redefineClasses` |

### T02 存量实例语义与对象图（批次 C 施工区）

| 场景 | 判定 | 接线 | 证据 | 一句话说明 |
|:--|:--|:--|:--|:--|
| T02.1 新增实例字段按新构造器初值重置 | COVERED | 手动 | `tests/src/AddFieldReloadProbe.java:82` | 断言新增字段补到 10（业务 `toString` 终值） |
| T02.2 新增静态字段初值 | PARTIAL | check | `tests/src/remold/ref/CrossClassInitFixTest.java` | 载体存在；未逐行审计断言 |
| T02.3 字段类型变更：**可赋值**旧值被迁移保留 | COVERED | 手动 | `tests/src/TypeChangedFieldResetProbe.java:192` | R2 断言 survivor 读回 `old-payload`（"an ASSIGNABLE migrated value is KEPT"） |
| T02.4 类型变更：不可赋值/基本类型 → 槽位默认 | COVERED | 手动 | `tests/src/FieldTypeMatrixProbe.java:48-55`、`:150-170` | bare redefine 6 格 × 3 种读法（getfield/反射/消费时 checkcast） |
| T02.5 类型变更默认放行（无 `@RemoldReinit`） | COVERED | check | `tests/src/LayoutGateWiringTest.java:489` | `WAIVE_REINIT` + `dropped` 为空；单元级决策 |
| T02.6 类型变更 + 悬挂读者 → REJECT | COVERED | check | `tests/src/LayoutGateWiringTest.java:265-272` | 双断言：空读者 WAIVE / 有读者 REJECT，互为对照 |
| T02.7 静态字段类型变更 → REJECT | COVERED | check | `tests/src/LayoutGateWiringTest.java:76-84` | `staticTypeChangeDropsWholeGroup` |
| T02.8 类型变更 + 初值不可提取 → REJECT | PARTIAL | check | `tests/src/remold/RecordAndReinitExtractabilityGateTest.java:133`、`:151`、`:169`、`:184` | 决策级；未断言拒绝后旧实例续跑 |
| T02.9 类型变更进 InitFix 提取新初值 | PARTIAL | check | `tests/src/FieldTypeChangeInitFixTest.java:101` | 断言 `FieldStatus.ACCEPTED` + `patchGenerated`（**代理信号**），无值终局 |
| **T02.10 类型变更默认路径的存量实例终局** | **GAP** | 无 | `tests/src/TypeChangedFieldResetProbe.java:176-178`（R1 仍期望默认 `LAYOUT-REJECT`，与 `8263b13` 后的默认放行冲突） | 默认路径下「survivor 最终读到什么」没有断言；唯一相关探针的 R1 期望已过期（见 §4.1） |
| T02.11 字段删除 + 无读者 → `WAIVE_NO_READERS` | PARTIAL | check | `tests/src/RemovedMemberReadersTest.java:52-54`；源码 `core/src/remold/LayoutDecisionEngine.java:344-349` | 有读者判定用例扎实；「无读者放行后实例续跑」未逐行审计 |
| T02.12 字段删除 + 扫描未完成 → REJECT | PARTIAL | check | `tests/src/remold/RemovedMemberScanIsolationTest.java`；源码 `LayoutDecisionEngine.java:323-334` | 门禁逻辑清楚（不许退回 liveness），测试未逐行审计 |
| T02.13 字段删除 + 有读者 → REJECT | PARTIAL | check | `tests/src/RemovedMemberReadersTest.java`（JVMS 5.4.3.2 六档） | 同上 |
| T02.14 继承遮蔽新增字段（祖先槽值被复制） | COVERED | 手动 | `tests/src/ShadowFieldInitFixProbe.java:241-252` | 三层夹具断言 `mid/leaf/anon` 的 `x`/`ver` 终值 |
| T02.15 共享引用 / 循环引用 / 集合内容跨多轮 | GAP | 无 | — | 无对象图形态用例（批次 C 的核心增量） |
| T02.16 多轮热更（改初值→改类型→新增字段+lambda） | COVERED | 手动 | `tests/src/AddFieldReloadProbe.java:81-83` | 三轮终值 + `@OnReload` 触发 |
| T02.17 record 组件新增（有实例 REJECT / 无实例 WAIVE） | PARTIAL | check | `tests/src/remold/RecordAndReinitExtractabilityGateTest.java:169-184`；源码 `LayoutDecisionEngine.java:259-273` | 决策级 |
| T02.18 跨类初值依赖（新增字段读他类静态） | PARTIAL | 手动 | `tests/src/CrossClassInitFixProbe.java:58-60` | 断言 `Y.base==9`；该任务**不在 `probeAll`** |

### T03 并发热更与线程安全（批次 E 施工区）

| 场景 | 判定 | 接线 | 证据 | 一句话说明 |
|:--|:--|:--|:--|:--|
| T03.1 热更窗口内并发读新增字段 | COVERED | CI | `tests/src/TwoPhaseProbe.java:400-435` | 50k 实例 + reader 线程，`two_phase=false` 对照组稳定 NPE（红基线） |
| T03.2 多线程并发请求热更串行化 | COVERED | e2e | `tests/src/ConcurrencyAssert.java:98-131`（接线 `tests/build.gradle:471-490`） | 真实 agent 下断言 `peakConcurrentHotswaps()==1` |
| T03.3 存量实例并发调旧/新方法 | COVERED | CI | `tests/src/LiveDcevmTest.java:392-397` | 见 T01.2 |
| T03.4 重定义期间并发首次加载对齐类 | COVERED | CI | `tests/src/LiveDcevmTest.java:345-390` | `preRegister` 消竞态，断言并发线程读到 `UNUSED_V2` |
| T03.5 热更时并发反射读 | PARTIAL | 手动 | `tests/src/ParameterAnnotationDriftProbe.java:305-330` | 单 reader 循环读**元数据**，不是业务方法；无多线程写竞争 |
| T03.6 遍历 `EnumMap`/`EnumSet`（枚举追加形态） | PARTIAL | 脚本 | `tests/enum-append-probe/`（42 次独立 JVM）；读数 `docs/runtime/04-enum-constant-append-infeasibility.md` | 只在已被设计拒绝的形态下验证 |
| T03.7 序列化（热更期间/之后 `writeObject`/`readObject`） | GAP | 无 | `grep ObjectOutputStream` = 0 命中 | 「新增字段 + 旧流反序列化」静默 0/null 的经典形态零覆盖 |
| T03.8 热更事务窗口内发生 GC | GAP | 无 | `docs/vcs/06-b1-gc-baseline-readings.md:52-60` | 唯一读数 0ms（分辨率限制）且采样在 settle 之前 |
| T03.9 与 `<clinit>` 竞争 | PARTIAL | 无 | `docs/status.md`（未初始化宿主跳过）；`CrossClassInitFixProbe.java:58-60` | 覆盖「未初始化 → 跳过」，无「`<clinit>` 进行中触发热更」 |
| T03.10 与业务锁竞争 | PARTIAL | 手动 | `tests/src/ConcurrencyAssert.java:77-97` | 只测 `HOTSWAP_LOCK` 自身可重入/释放 |
| T03.11 多轮交错残留（上轮 pending 未清时下一轮） | PARTIAL | 手动 | `tests/src/VcsGcBaselineProbe.java:45`（30+30 轮串行） | 全串行，无交错 |
| T03.12 停滞看门狗 | PARTIAL | check | `tests/src/remold/startup/BatchWatchdogTest.java`（时钟驱动） | 单元级，不覆盖真实 STW 场景 |

### T04 JVM 缓存与运行时一致性（批次 D 施工区）

| 场景 | 判定 | 接线 | 证据 | 一句话说明 |
|:--|:--|:--|:--|:--|
| T04.1 成员级反射元数据漂移（跨 3 运行时读数） | PARTIAL | 手动 | `docs/offset/01-offset-and-reflection-cache.md:222-227`；`tests/src/remold/evict/ParameterAnnotationDriftTest.java`；`metadataDriftWarnProbe` 挂 `check` | 读数是文档级，门禁只保证「检测函数被调用」 |
| T04.2 热更前的旧反射句柄继续用 | PARTIAL | 手动 | `docs/offset/01-offset-and-reflection-cache.md:197-201` | 已实测「静默旧值」/JBR21 抛 `GenericSignatureFormatError`；Remold 只 WARN 点名 |
| T04.3 `getDeclaredFields()` 内容/偏移一致性 | GAP | 无 | `tests/src/ShadowFieldInitFixProbe.java:31-36`、`tests/src/AnonFieldShapeProbe.java:22-24` | 两个探针**刻意回避**该 API（注释称偏移可能陈旧），无人钉成断言 |
| T04.4 `getDeclaredConstructors()` | GAP | 无 | — | 无热更前后对照 |
| T04.5 类级泛型签名（`getGenericSuperclass()`） | GAP | 无 | `docs/offset/01-offset-and-reflection-cache.md:258-262` | 文档自认「不检测、不 WARN」，读数只记运行时刷新差异 |
| T04.6 `Class.reflectionData` 反射入侵刷新 | REJECT-BY-DESIGN | — | `docs/offset/01-offset-and-reflection-cache.md:104-105` | JDK 12+ 已屏蔽；JVM 用 `classRedefinedCount` 自动重建，禁反射入侵 |
| T04.7 `MethodHandle` getter/setter 跨 redefine | PARTIAL | 手动 | `tests/src/OffsetStabilityProbe.java:823`；`docs/status.md`（自愈读数） | 只到「自愈到新偏移」，无「MH 必须指向新方法体」终局 |
| T04.8 `VarHandle` 旧偏移 | PARTIAL | 手动 | `tests/src/remold/offset/OffsetScannerTest.java:105-108`；`SuperclassDriftGate` | 覆盖「错读 + 拦截」，不含「放行后继续用」 |
| T04.9 `ConstantCallSite`/`MutableCallSite`/`VolatileCallSite` | GAP | 无 | `ConstantCallSite` 只出现在生产 `core/src/remold/ref/HotswapBridge.java`；测试只有描述符字符串 | 无任何 API 级用例 |
| T04.10 `enumConstants`/`enumConstantDirectory` | REJECT-BY-DESIGN | 脚本 | `tests/enum-append-probe/`；`tests/src/remold/EnumAlignmentGateWiringTest.java:207-209` | 追加形态维持拒绝；「只改方法体」无需刷新 |
| T04.11 第三方框架反射缓存驱逐 | PARTIAL | check | `tests/src/remold/evict/ReflectionCacheManagerTest.java` | 只有 Arc 一条真终局；Gson/Jackson 未测（`docs/offset/01-offset-and-reflection-cache.md:280`） |
| T04.12 agent 自身字节缓存窗口一致性 | COVERED | check | `tests/src/remold/SourceBytecodeCacheStageTest.java:44-108` | 窗口内读方只读已提交版本 |
| T04.13 枚举常量体类（`ACC_ENUM`）批次路由 | COVERED | check | `tests/src/EnumConstantBodyRoutingTest.java:15-17` | 与匿名类同形但必须独立处理 |

### T05 方法结构与分派变更

| 场景 | 判定 | 接线 | 证据 | 一句话说明 |
|:--|:--|:--|:--|:--|
| T05.1 方法删除 + 无读者 → 放行 | PARTIAL | check | `tests/src/RemovedMemberReadersTest.java` | 载体存在，未逐行审计 |
| T05.2 方法删除 + 悬挂读者 → REJECT（NSME/AME） | PARTIAL | check | 同上；`tests/src/remold/ref/UpdateRefLinkageGateTest.java:58` | 分类级断言 |
| T05.3 合法回退祖先实现 → 放行 | PARTIAL | check | `tests/src/RemovedMemberReadersTest.java`（JVMS 5.4.6 档） | 未逐行审计 |
| T05.4 抽象方法缺失（`AbstractMethodError`） | PARTIAL | check | `tests/src/remold/ref/UpdateRefLinkageGateTest.java:58` | 分类函数级 |
| T05.5 方法删除 + 扫描未完成 → REJECT | 未审计 | 无 | `core/src/remold/LayoutDecisionEngine.java:200-213`（源码口径） | 只有源码逻辑，仓内未见针对性断言；按「未审计」计 |
| T05.6 方法签名（描述符）变更 | 未审计 | 无 | — | 未见专用载体 |
| T05.7 重载增删与调用点解析 | GAP | 无 | — | 无 |
| T05.8 接口增删（`instanceof` 跟随） | PARTIAL | 手动 | `tests/src/HierarchyChangeProbe.java:35-36` | 该任务**不在 `probeAll`** |
| T05.9 父类变更按名拒绝 + 类仍可用 | PARTIAL | 手动 | `tests/build.gradle:1561-1564`（任务描述）+ `HierarchyChangeProbe` | 同上 |
| T05.10 桥接/合成方法保留 | PARTIAL | check | `tests/src/LambdaBridgeAlignTest.java:56-65` | 断言旧键仍在（否则老实例 NSME） |
| T05.11 抽象 ↔ 具体翻转 | GAP | 无 | — | 无 |
| T05.12 方法表顺序重排 | PARTIAL | 手动 | `tests/src/MethodOrderTest.java:157` | 组内顺序硬判据 |

### T06 反射与动态调用（批次 D 施工区）

| 场景 | 判定 | 接线 | 证据 | 一句话说明 |
|:--|:--|:--|:--|:--|
| T06.1 热更前创建 lambda、之后继续调用 | COVERED | 手动 | `tests/src/LambdaBridgeProbe.java:17-40` | 4 场景骨架含 `drop-same-name`；结论是实测 NSME |
| T06.2 旧调用路径 → 幽灵体/保留体 | COVERED | check | `tests/src/OrphanBodyRetentionTest.java:124-130` | 断言反射调用返回 `drop:7:v1` |
| T06.3 `invokedynamic` 站点重编号/前插/删除 | COVERED | check | `tests/src/LambdaAlignTortureTest.java:75-77` | 「换无关 body」负对照变红 |
| T06.4 捕获表变化 → 捕获桥 | COVERED | check | `tests/src/LambdaBridgeAlignTest.java:56-65` | 旧键保留 + 新键生成 |
| T06.5 `Proxy` 动态代理 + 接口演化 | GAP | 无 | `tests/src/remold/RedefineEntryGateTest.java:658` 等 20+ 处 `newProxyInstance` 全为打桩 | 无「接口 redefine 后旧 Proxy 实例调新方法」用例 |
| T06.6 lambda 序列化（`SerializedLambda`/`writeReplace`） | GAP | 无 | `grep ObjectOutputStream` = 0；`fixDeserializeSwitch` 无测试指向 | 与 T03.7 同源缺口 |
| T06.7 `MethodHandle` 绑定旧合成方法 | PARTIAL | check | `tests/src/MethodRefForwardTest.java:171-200` | 只覆盖「删方法后 MH 绑幽灵桩」 |
| T06.8 无绑定方法引用跨代身份 | REJECT-BY-DESIGN | — | `docs/status.md`（风险 31：名字+描述符不含跨代证据） | 判据缺失，硬配=按名字猜 |
| T06.9 v1→v5 多轮 lambda 链 | PARTIAL | check | `tests/src/Pr3MultiRoundHotSwapTest.java:95-96` | 主要字节级对齐，末轮才真加载 |

### T07 字段布局与安全门

| 场景 | 判定 | 接线 | 证据 | 一句话说明 |
|:--|:--|:--|:--|:--|
| T07.1 兼容新增 → `COMPATIBLE` 放行 | PARTIAL | check | `tests/src/LayoutGateRulesTest.java` | 未逐行审计 |
| T07.2 类型变更 verdict | COVERED | check | `tests/src/LayoutGateAssert.java:128` | `int→long` 同名 → `CHANGED_FIELD_TYPE` |
| T07.3 枚举常量顺序变更 → REJECT | COVERED | check | `tests/src/remold/EnumSwitchReorderGateTest.java:86-87`、`:194` | ordinal 语义保护 |
| T07.4 枚举常量集合变更 → REJECT | COVERED | check | `tests/src/remold/EnumSwitchReorderGateTest.java:136-138` | `ENUM_CONSTANT_SET_CHANGED` 绝不可兼容放行 |
| T07.5 record 组件新增 | PARTIAL | check | `tests/src/remold/RecordAndReinitExtractabilityGateTest.java:169-184`；源码 `LayoutDecisionEngine.java:259-273` | 有实例 REJECT / 无实例 WAIVE，决策级 |
| T07.6 静态性翻转（删旧+加新） | PARTIAL | check | `tests/src/LayoutGateRulesTest.java` | 未逐行审计 |
| T07.7 父类实例字段漂移 → REJECT | PARTIAL | check | `tests/src/remold/SuperclassDriftGateTest.java:31-43` | 空索引/无持有者放行 + 有持有者拦截 |
| T07.8 `layout_gate=warn` 强制放行路径 | PARTIAL | 手动 | `tests/src/TypeChangedFieldResetProbe.java:182-192` | 与新默认放行共存语义未重钉 |
| T07.9 连续拒绝不刷屏 + 账本 | PARTIAL | check | `tests/src/remold/HotswapSkipSummaryTest.java:69-70` | 摘要行契约 |
| T07.10 匿名类合成字段删除走 `LayoutGate.check` | PARTIAL | check | `tests/src/remold/AnonLayoutGateAmbiguityTest.java` | 未逐行审计 |
| T07.11 `@RemoldReinit` 继承字段 scope 门 | PARTIAL | check | `tests/src/remold/ReinitScopeGateTest.java:59-60` | 未逐行审计 |
| T07.12 T0 零值等价字段不生成补丁 | PARTIAL | 手动 | `core/src/remold/ref/InitFix.java:3065-3090`（源码口径）+ `ShadowFieldInitFixProbe` | 机制清楚，缺独立「补丁数为 0」断言 |
| T07.13 对齐后字段布局不匹配 → 拒绝 | COVERED | check | `tests/src/remold/FieldLayoutValidationTest.java:38-40` | 原因串点名 `post-rename field layout mismatch` |
| T07.14 初值不可切片的整类拒绝（InitFix 侧） | PARTIAL | 手动 | `tests/src/remold/InitFixUnexpressibleInitTest.java:38-39`；`initFixUnexpressibleProbe`（不在 `probeAll`） | 拒绝名单断言，缺「存量实例留旧版本」终局 |
| T07.15 枚举 `$SwitchMap$` 对齐 | PARTIAL | check | `tests/src/SwitchMapAlignTest.java:132-138` | 对齐层读数，非运行时 `switch` 终局 |

### T08 匿名类与 Lambda 拓扑对齐

| 场景 | 判定 | 接线 | 证据 | 一句话说明 |
|:--|:--|:--|:--|:--|
| T08.1 匿名类保名/幽灵化（叶子描述符变化） | COVERED | check | `tests/src/FixtureATest.java:176-185` | 中层保名、旧叶子幽灵化，按 name+desc |
| T08.2 匿名类歧义裁决 | PARTIAL | check | `tests/src/AnonClassAmbiguityTest.java` | 未逐行审计 |
| T08.3 嵌套匿名类槽位位移 | PARTIAL | 手动 | `tests/src/DeepNestProbe.java:446`、`:522` | Tier 判定断言 |
| T08.4 lambda 前插/删除/重排/只改体 | COVERED | check | `tests/src/LambdaAlignTortureTest.java:75-77` | 每变体跑 javac 8/17/21 |
| T08.5 零捕获桥（S29） | PARTIAL | check | `tests/src/S29ZeroCaptureBridgeTest.java` | 未逐行审计 |
| T08.6 孤儿 lambda 旧体保留 + 存活性回退 | COVERED | check | `tests/src/OrphanBodyRetentionTest.java:124-130` | 仍调 `onOrphanInvoked`，返回策略值 |
| T08.7 Kotlin 匿名序列（真实 kotlinc） | PARTIAL | 手动 | `tests/build.gradle:1580`（`kotlinAnonSequenceProbe`，不在 `probeAll`） | 三轮极端序列 |
| T08.8 Kotlin `object`/`apply` 静态持有者重放 | PARTIAL | 手动 | `tests/src/ApplyInitializerReplayTest.java`；`kotlinApplyProbe` | 白名单通道，默认关闭 |
| T08.9 匿名宿主解析/重命名传播 | PARTIAL | check | `tests/src/remold/AnonHostResolverTest.java`、`AnonRenamePropagationTest.java` | 未逐行审计 |
| T08.10 Kotlin 宿主名后缀匿名类族 fail-closed | PARTIAL | check | `tests/src/remold/KotlinAnonFamilyDropTest.java` | 未逐行审计 |
| T08.11 Mixin 合成成员对齐 | PARTIAL | check | `tests/src/MixinMemberAlignTest.java` | 未逐行审计 |
| T08.12 匿名类数量上限/对齐超时负向夹具 | GAP | 无 | `docs/status.md`（`MAX_ANON_PER_HOST` / `ALIGN_TIMEOUT_MS` 实现存在；负向夹具缺） | 超时闸门连负向夹具都没有 |
| T08.13 匿名类 `$N` 位移映射正确性 | PARTIAL | 手动 | `tests/src/AnonClassTest.java:66`、`:98-100` | `lambda$setup$0/$1` 名字断言 |

### T09 GC 与内存压力（批次 E 施工区）

| 场景 | 判定 | 接线 | 证据 | 一句话说明 |
|:--|:--|:--|:--|:--|
| T09.1 热更期间 Full/Young GC | GAP | 无 | `docs/vcs/06-b1-gc-baseline-readings.md:52-60` | 唯一读数 0ms，采样在 settle 前，无 `-Xlog:gc*` 对齐 |
| T09.2 堆接近上限 / OOM 注入 | GAP | 无 | 所有 Gradle 探针 `maxHeapSize="1g"`（如 `tests/build.gradle:964`） | 无 `-Xmx` 压缩、无 OOM 注入 |
| T09.3 Metaspace 增长 / 上限 | GAP | 无 | `tests/src/MetaspaceGrowthProbe.java:30`（`ROUNDS=25`，**不在 `probeAll`/CI**）；`docs/` grep `metaspace` 0 命中 | 「5x 增长」反馈至今无可引用读数 |
| T09.4 临时 `ClassLoader` 泄漏 | PARTIAL | check | `tests/src/EphemeralLoaderArbitrationTest.java` | 覆盖副本语义，无「N 轮后确实回收」 |
| T09.5 大对象图迁移内存峰值 | PARTIAL | 手动 | `docs/status.md`（1M 实例遍历 0.87s / 结果数组 4MiB） | 无迁移期间堆峰值 |
| T09.6 多轮内存增长曲线 | PARTIAL | 手动 | `tests/src/VcsGcBaselineProbe.java:45`（30+30 轮）；`docs/vcs/06` | 夹具 16MB 量级、30 轮封顶 |
| T09.7 并发分配 + 两阶段窗口 | PARTIAL | CI | `tests/src/TwoPhaseProbe.java:400-435` | 有 reader 线程与 50k 存量，无 GC 压力 |
| T09.8 弱键/弱引用表回收 | COVERED | check | `tests/src/remold/ref/StageBInstanceCacheTest.java:66-100` | 双弱 + GC 后清 |
| T09.9 `loader` 弱引用配额回收 | PARTIAL | check | `tests/src/remold/AlignmentMetaStoreBudgetTest.java` | 单元级 |

### T10 恶意输入与字节码 Fuzzing（批次 B 施工区）

| 场景 | 判定 | 接线 | 证据 | 一句话说明 |
|:--|:--|:--|:--|:--|
| T10.1 坏魔数 | COVERED | check | `tests/src/remold/RedefineEntryGateTest.java:64` | 断言拒绝且**绝不调用** `redefineClasses`（`:589`） |
| T10.2 常量池截断 | COVERED | check | 同上 `:81` | 常量池逐项走查越界 → 拒绝 |
| T10.3 `major` 越界/不可信 | COVERED | check | 同上 `:93`、`:223` | 上限由运行 JVM 推导（`Runtime.version().feature()+44`） |
| T10.4 二进制名不符 | COVERED | check | 同上 `:104` | `this_class` 名字按字节比对（modified UTF-8 重编码） |
| T10.5 `this_class` 之后截断/ASM 结构非法 | COVERED | check | 同上 `:120` | 第二道 `ClassReader.accept` 全结构解析 |
| T10.6 增补字符类名正反例（防误拒合法字节） | COVERED | check | 同上 `:145`、`:163` | 假阳性对照 |
| T10.7 校验字节 == 送进 `redefine` 的同一实例（无 TOCTOU） | COVERED | check | 同上 `:182`、`:201` | `assertSame` 口径 |
| T10.8 现代常量池条目（Dynamic/Module/Package） | COVERED | check | 同上 `:254`、`:274`、`:297` | 手工常量池走到末尾 |
| T10.9 裸 `redefineClasses` 调用点守卫 | COVERED | check | `tests/src/remold/RedefineEntryGateCoverageTest.java:114-132` | 新增裸调用点立刻变红 |
| **T10.10 畸形输入端到端（拒绝后旧版可用 + 无副作用）** | **GAP** | 无 | — | 现状只到「Java 边界不送进 JVM」；无子进程级「拒绝后实例/缓存/台账干净」 |
| T10.11 字节码级 fuzz（CP 合法但指令非法/栈不平/缺 `Code`） | GAP | 无 | `grep -ri fuzz` 全仓 0 | 门只 `accept` 不校验指令流；`LinkageError` 熔断无对应输入用例 |
| T10.12 资源耗尽（超大类 / CP 溢出 / 深嵌套恶意形态） | GAP | 无 | `docs/status.md`（匿名类上限实现存在，负向夹具缺） | 无资源上限负向用例 |
| T10.13 元数据异常（注解/签名损坏） | PARTIAL | 手动 | `docs/offset/01-offset-and-reflection-cache.md:214-220` | 4 种损坏形态只有 2 种能被捕获（文档已登记边界） |
| T10.14 拒绝后旧版本继续可用（E2E） | COVERED | 手动 | `tests/src/LayoutRejectRecoverProbe.java:139-175` | reject 保活状态/缓存、无 pending 中毒、下一轮合法生效 |
| T10.15 JBR 25 真机 VM 崩溃回归（风险 13 残余①） | GAP | 无 | `docs/status.md`（"本机无 JBR 25"已失效，见 §5） | 崩溃形态本机可复现但无回归用例 |
| T10.16 包级异常（密封包/模块边界） | PARTIAL | 无 | `RedefineEntryGateTest.java:104-118`；`ModuleOpener` 无单测 | 无「密封包内类热更」「缺 `--add-opens`」用例 |

### T11 长时间与连续热更（批次 F 施工区）

| 场景 | 判定 | 接线 | 证据 | 一句话说明 |
|:--|:--|:--|:--|:--|
| T11.1 连续 30 轮 | PARTIAL | 手动 | `tests/src/VcsGcBaselineProbe.java:45`（`PHASE_ROUNDS=30` 硬编码，未接 `-D`） | 边长 30 轮、16MB 夹具 |
| T11.2 连续 100 / 1000 轮 | GAP | 无 | 同上（`private static final`，无法参数化） | 连「临时跑 1000 轮取证」都做不到 |
| T11.3 混入失败轮后仍收敛 | PARTIAL | 手动 | `tests/src/LayoutRejectRecoverProbe.java`、`VcsA14Probe` | 每形态只 1 次失败 + 1 次恢复 |
| T11.4 长跑台账/窗口收敛 | COVERED | check | `tests/src/remold/vcs/ChangesetTickTest.java`；`vcsLedgerGcProbe`（30 轮索引收敛） | 窗口淘汰 + 未闭环债务保留 |
| T11.5 轮数 → 内存/日志增长曲线 | GAP | 无 | 只有 30 轮/16MB 一条曲线 | `bytecodeCache`/`sourceBytecodeCache`/`INVENTED_SLOTS` 无读数 |
| T11.6 旧实例跨 V1→V5 长期存活 | PARTIAL | check | `tests/src/Pr3MultiRoundHotSwapTest.java:95-96` | 主要字节级对齐，末轮才真加载 |
| T11.7 no-op 轮零副作用 | COVERED | check | `tests/src/remold/mixin/MixinInnerClassHotSwapTest.java`；`RedefineSummaryTest` | 同字节短路 + 禁打成功行 |
| T11.8 构建触发器/防抖 soak（输入侧） | PARTIAL | 手动 | `tests/src/BuildTriggerProbe.java`（`buildTriggerProbe` 不在 `probeAll`） | 输入侧稳定性 |
| T11.9 停滞看门狗长跑行为 | PARTIAL | check | `tests/src/remold/startup/BatchWatchdogTest.java` | 单元级 |

### T12 JDK 与环境兼容性

| 场景 | 判定 | 接线 | 证据 | 一句话说明 |
|:--|:--|:--|:--|:--|
| T12.1 javac 8/11/17/21/25 **编译**矩阵 | COVERED | check | `tests/build.gradle:302-330`（`requiredJdkMajors`，缺工具链直接 `GradleException`） | 编译矩阵，**不是运行时矩阵** |
| T12.2 JDK 25 运行时（标准 HotSpot，enhanced=false） | PARTIAL | CI | `tests/build.gradle:274-276`；`tests/src/EnhancedHotswapGateTest.java:96-108` | 全量 JUnit 走降级路径；无 JBR 25 端到端 |
| T12.3 JBR 21 运行时 | COVERED | CI | `ci.yml` 的 `test-dcevm` job（`liveDcevmTest`/`vcsPackProbe`/`vcsTwoPhaseProbe`） | 探针级覆盖 |
| T12.4 JBR 25 运行时 | PARTIAL | CI | `ci.yml:142`（`jbr: ['17','21','25']`）只跑 `p05Probe`/`twoPhaseProbe` | 无 InitFix/对齐/布局门端到端 |
| T12.5 JDK 17 运行时 | PARTIAL | CI | `p05-probe` 的 17 腿；`docs/status.md`（`deoptimization` tag 不存在 → `EVIDENCE-MISSING`） | deopt 证据缺失 |
| T12.6 JDK 11 运行时（TravaJDK/DCEVM） | GAP | 无 | `AGENTS.md` 的运行时前提；本机无 TravaJDK | 只有厂商字符串识别（`EnhancedHotswapGateTest`） |
| T12.7 JDK 8 运行时 | REJECT-BY-DESIGN | — | `docs/status.md`（运行期下限 JDK 11，v55 产物 JDK 8 无法加载） | 8 只作为 javac 工具链 |
| T12.8 GC 矩阵（G1/Parallel/Serial/ZGC/Shenandoah） | GAP | 无 | 全仓 `-XX:+Use*GC` 只在 HeapWatch 夹具（复刻真机） | 无「同探针 × 多 GC」对照 |
| T12.9 `-Xint` / `-Xcomp` / 编译档 | GAP | 无 | 全仓 0 命中 | 对「deopt 后读者是否看新值」是决定性变量 |
| T12.10 堆 / Metaspace 上限 | GAP | 无 | 见 T09.2/T09.3 | 无 `-XX:MaxMetaspaceSize` |
| T12.11 模块开放参数缺失时的降级 | PARTIAL | 无 | 所有任务硬编码 `--add-exports`；`core/src/remold/ModuleOpener.java` 无单测 | 「用户不传参数能否跑通」无用例 |
| T12.12 厂商/能力探测与降级 | COVERED | check | `tests/src/EnhancedHotswapGateTest.java`（9 用例，含真实 VM option 对照） | 不靠参数文本推断 |
| T12.13 原生库跨平台 | COVERED | CI | `ci.yml` 的 `build-native` job | 与热更语义无关，仅记录事实 |
| T12.14 新 javac × 旧 `-target` 交叉编译 | GAP | 无 | `docs/status.md`（已登记待办） | 无用例 |

---

## 4. 结论摘要

### 4.1 本轮最重要的发现：类型变更「默认放行」缺默认路径终局（T02.10）

**已观测（静态阅读，未复跑）**：

1. `8263b13` 把实例字段类型变更改为**默认放行**：`LayoutDecisionEngine` 的 `CHANGED_FIELD_TYPE` 分支在
   「非静态 + 有存活实例 + 初值可提取/无初值」时返回 `WAIVE_REINIT`，仅静态字段改类型与悬挂读者/不可提取初值仍拒绝
   （`core/src/remold/LayoutDecisionEngine.java:276-320`）。
2. 该提交新增的日志文案声称 "existing instances will be reset from the new constructor initializer (old values are not migrated)"
   （`core/src/remold/BatchLayoutCoordinator.java` 的 `[LAYOUT-REINIT]` 行；`core/src/remold/AnnotationTransformer.java` 同文案）。
3. 但 `aee53ab` 曾**回退**「无条件写类型变更字段」，理由是 bare redefine 实测：可赋值旧值会被 DCEVM **保留**
   （`tests/src/FieldTypeMatrixProbe.java:48-55` 的 `same-class`/`subclass`/`new-interface` 格；
   `tests/src/TypeChangedFieldResetProbe.java:192` 断言 survivor 读回 `old-payload`）。回退后补丁走常规
   「槽位仍为类型默认值才写」的守卫（`core/src/remold/ref/InitFix.java:3065-3095` 的 T0 段与注释）。
4. 二者叠加后的**推断**（未复跑，需 JBR 21 证据）：在默认放行路径上，**可赋值**旧值不会被重置成新构造器初值，
   而是原对象留在新描述符槽位里 —— 与 `[LAYOUT-REINIT]` 的日志文案相反。这属于
   「日志/文档声称的行为 ≠ 实测行为」，即 A2 要禁止的形态（代理信号反过来掩盖了终局）。
5. 唯一能验证它的探针 `tests/src/TypeChangedFieldResetProbe.java:176-178` 的 R1 仍断言「默认模式 LAYOUT-REJECT」，
   在 `8263b13` 之后该断言应当变红 —— 即该探针对新默认行为**已过期**（本批次未复跑确认）。

**处置**：本文件不下「实现有缺陷」的结论，只登记为 T02.10 GAP + 一条 P0 缺口
（[`02-gap-backlog.md`](02-gap-backlog.md) 第 1 条），由批次 C 用 JBR 21 复跑
`fieldTypeMatrixProbe` / `typeChangedFieldResetProbe` 取终局判定。

### 4.2 计数（本文件表格逐行统计）

| 判定 | 行数 | 占已判定行 |
|:--|:--:|:--:|
| COVERED | 44 | 30% |
| PARTIAL | 70 | 48% |
| REJECT-BY-DESIGN | 5 | 3% |
| GAP | 26 | 18% |
| 未审计 | 2 | 1% |
| **合计** | **147** | 100% |

（计数口径：`awk` 逐行解析本文件 §3 的矩阵行，判定词取自第 3 列；改动表格后需重跑同样统计。）

按域 GAP 数：T01 1 · T02 1 · T03 2 · T04 4 · T05 2 · T06 2 · T07 0 · T08 1 · T09 3 · T10 3 · T11 2 · T12 5（合计 26）。
**GAP 最密的是 T12（环境矩阵，5）、T04（缓存，4）、T09/T10（3）**。

按接线分布（COVERED+PARTIAL 共 114 行）：`check` 64 行（56%）、`CI` 10 行（9%）、`e2e` 1 行、`手动` 33 行（29%）、
`脚本` 2 行、`无` 4 行。即**约 29% 的现有机制证据只有手动探针**，改坏它们不会让任何门禁变红（§0 F3/F5）。

### 4.3 Top GAP（完整排序与施工形态见 [`02-gap-backlog.md`](02-gap-backlog.md)）

1. 类型变更默认路径的存量实例终局（T02.10，P0 静默损坏）。
2. JBR 25 真机 VM 崩溃回归（T10.15，P0 进程死亡）。
3. 字节码级 fuzz（T10.11，P0 崩溃/半完成）。
4. 序列化路径（T03.7，P0 静默丢值）。
5. `getDeclaredFields()` 偏移一致性口径（T04.3，P0 静默错误读数）。
6. 类级泛型签名检测缺位（T04.5，P1 静默旧值无 WARN）。
7. `CallSite` 三族跨 redefine（T04.9，P1）。
8. `Proxy` + 接口演化（T06.5，P1）。
9. GC/堆/Metaspace 上限与读数（T09.1-T09.3，P1）。
10. 100/1000 轮连续 + 失败混入（T11.2，P1 无回归保护）。

### 4.4 最值得马上做的一条

**T02.10**：它是本轮唯一「新机制默认路径把用户数据暴露在静默错误值上、且现有探针的期望已经过期」的组合。
最小成本：在 JBR 21 上复跑两个既有探针（`-Pp05.jbr=/opt/idea/jbr`），把
`fieldTypeMatrixProbe` 的 assignable 格与 `typeChangedFieldResetProbe` 的 R2 读数对齐，
即可判定「保留旧值」是设计意图还是与日志文案冲突；两条命令、无需新夹具。

---

## 5. 文档 ↔ 事实不一致清单（供 Lead 修文档，不在本批次写域内）

| # | 文档说法 | 实际事实（已观测） | 影响 |
|:--:|:--|:--|:--|
| D1 | `docs/status.md` 风险 13 残余①「本机无 JBR 25，VM 崩溃形态未真机复现」 | 本机存在 `/home/ubuntu/deopt-study/jbr/ext25`（25.0.4.1，接受 `AllowEnhancedClassRedefinition`） | T10.15 从「不可测」变为「可测但未测」 |
| D2 | `docs/status.md` 写 `p05-probe` 是 JBR **17/21** 矩阵 | `.github/workflows/ci.yml:142` 是 `jbr: ['17','21','25']` | 3 腿而非 2 腿；JBR 25 证据存在但只覆盖 `p05Probe`/`twoPhaseProbe` |
| D3 | `AGENTS.md` 把 JDK 11（TravaJDK/DCEVM）列为运行时前提 | 只有厂商字符串识别用例；本机无 TravaJDK，无任何运行时证据（T12.6） | 前提未验证，应降级表述或补证 |
| D4 | `docs/status.md` 泛指 CI「Test Matrix javac 8/11/17/21/25」 | 那是**编译器**矩阵；运行时矩阵只有 JDK 25 标准 HotSpot + JBR 21（+17/25 的 p05 单点） | 易被读成运行时矩阵（T12.1 vs T12.2-T12.5） |
| D5 | `docs/offset/01-offset-and-reflection-cache.md` 的 §5.2 读数列被读成「类级已覆盖」 | 同文件 `:258-262` 自认类级 `Signature` 不检测、不 WARN | T04.5 必须按「未覆盖」计 |
| D6 | `tests/src/ConcurrencyAssert.java` 头部 javadoc 称「尚未接入真实夹具」 | 同文件 `:98-131` 已是真实 agent 下的并发实测 | 文档滞后，以代码为准（T03.2） |
| D7 | `docs/adversarial/00-program.md` §2 机制事实第 1 条「旧值不搬移」/ 第 2 条「按新构造器初值重置」 | 类型变更可赋值时 DCEVM **保留**旧值（T02.3 实测读数）；「重置」只在不可赋值/基本类型成立 | 需按 T02.3/T02.4 拆分表述（与 §4.1 同一问题） |

---

## 6. 未审计面（不得读成通过）

- `core/src/` 只按 grep 读了被引用处（`LayoutDecisionEngine`、`InitFix`、`RemoldAgent.definitionProblem`、
  `RedefineEntryGate`、`ClassDiffUtil`、`HotswapBridge` 头部）；其余实现未读，因此**本文件不判实现正确性**。
- `plugin-{fabric,mixin,forge,arc,mc-toast}/`、`gradle-plugin/`、`panama/` 源码未读；
  `docs/mixin/`、`docs/topology/`、`docs/lambda/`、`docs/initfix/` 未全文读（只回查了被引用章节）。
- `tests/src/` 共 192 个顶层文件：**只精读了约 45 个**（各表引用者）。任何未在本文件出现的测试，
  其语义我都没有断言过；表内 `未逐行审计` 的 PARTIAL 行即属此类。
- 外部容器/脚本探针（`tests/fabric-mixin-probe/`、`tests/neoforge-mixin-probe/`、`tests/fabric-gametest-1.21.4/`、
  `tests/value-replay-probe/`、`tests/enum-append-probe/`、`tests/jbr-dcevm-shadowed-field/`）只读了 README/脚本形态，
  未跑、未读证据文件。
- 本批次未运行任何 JUnit / DCEVM 探针（Lead 限定只跑两条文档守卫），因此表中**没有任何本轮新增退出码**；
  所有「复用载体」结论均为文件与接线级核对。

## 7. 可复用载体（给批次 B/C/D 的现成骨架）

| 载体 | 形态 | 适用 | 运行方式 |
|:--|:--|:--|:--|
| `tests/value-replay-probe/` | 独立 `build.sh` + `run.sh` + `src/`，真实 `Instrumentation.redefineClasses` + 生产 `InitFix` | T02 存量实例/多轮 | `bash tests/value-replay-probe/build.sh` → `bash tests/value-replay-probe/run.sh`（`JBR_HOME`） |
| `tests/enum-append-probe/` | 每场景一个独立 JVM（42 次），逐场景读 `values()/valueOf/EnumMap/EnumSet/switch` | T03.6 / T04.10 | `bash tests/enum-append-probe/run.sh` |
| `tests/static-rewrite-probe/` | 单阶段 vs 两阶段 A/B + 非 enhanced 门禁 A/B，`OBS` 行落日志 | T06 旧调用路径 / T02 静态改写 | `bash tests/static-rewrite-probe/build.sh` → `bash tests/static-rewrite-probe/run.sh` |
| `tests/jbr-dcevm-shadowed-field/` | 最小 agent + 一次 `redefineClasses` 的极简骨架 | T10.15 / T03.8 子进程隔离 | `bash tests/jbr-dcevm-shadowed-field/build.sh` → `run.sh` |
| `remoldAgentDcevmProbe(...)` | Gradle `JavaExec` + `-javaagent` + `AllowEnhancedClassRedefinition` + `-Dremold.plugins=__probe_none__` | 批内新探针统一形态 | `./gradlew :tests:<task> -Pp05.jbr=/opt/idea/jbr`（`tests/build.gradle:1501-1533`） |
| `AgentFreshness.verify(...)` | 探针头部校验"真的是本次新 agent / 真的 enhanced" | 所有 DCEVM 探针（防空转） | 见 `tests/src/AgentFreshness.java`；`fieldTypeMatrixProbe`/`typeChangedFieldResetProbe` 已用 |
