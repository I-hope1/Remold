# 专项对抗测试计划：七方向逐条缺口审计与派工任务书

> **文档类型**：设计规格（本文件只定义"要写什么测试、按什么口径判定"；机制状态、残余风险与验收证据一律以 [`docs/status.md`](../status.md) 为准）
>
> 机器可校验的数据表是与本文件同目录交付的 [`tests/adversarial/plan-audit/plan.tsv`](../../tests/adversarial/plan-audit/plan.tsv)，
> 用 `bash tests/adversarial/plan-audit/check.sh` 校验（行数、状态枚举、证据路径存在性、`EXISTING` 行的符号可 grep）。

## 1. 审计方法

**输入**：用户给出的七方向攻击清单（IF/LA 各 10 条、两阶段事务 10 条 + 1 条核心判据、Mixin 10 条 + 3 条不变量、
物理布局/缓存 10 条、Enum/静态/JIT 7 条、真实环境 11 条，合计 **72 行**；
另加 2 行由本仓自查补登的缺口（`IF-X11`：`PENDING` 弱键生命周期；`PH-X08b`：序列化往返的缓解与支持范围），故数据表为 **74 行**）。行数不手算：以 `check.sh` 输出的 `rows=` / `declared=` 为准。

**读了什么**（只读取证，未改任何被测代码）：

| 类别 | 具体对象 |
|:--|:--|
| 状态与索引 | `docs/status.md`、`docs/code-map.md`、`docs/testing-guide.md`、`docs/adversarial/00-coverage-map.md`、`docs/adversarial/02-gap-backlog.md` |
| JUnit 层 | `tests/src/**`（234 个测试类、1527 条用例；逐类抽出 `@Test` 方法名建索引后再逐条对齐） |
| 探针层 | `tests/adversarial/{reject,soak,concurrency,runtime-matrix,runtimecache,objectgraph,mutation-redmap}/`、`tests/ktfix/` |
| 任务接线 | `tests/build.gradle` 的 `initFixOracle` / `p05Probe` / `dcevmProbeSuite` / `mixinProbe` / `e2eProbe` / `fullCheck` / `probeAll` / `rejectCorpusJvm` 定义 |
| 上一轮实测 | [`docs/testing/01-mutation-red-map.md`](01-mutation-red-map.md)（13 条变异，8 killed / 5 survived） |

**判定口径**（`EXISTING` 的门槛刻意设高，README 说"有"一律不算）：

| 状态 | 判定 |
|:--|:--|
| `EXISTING` | 有真实载体（`类#方法` 或探针脚本/任务），且断言落在**业务终局**（字段值/引用同一性/进程存活/报告内容），能指出断言到哪一层 |
| `PARTIAL` | 有载体但只覆盖二维中的一维（如只测顺序不测并发、只测单元层不测端到端、只测驱动不测 VM），缺口写在"缺什么"列 |
| `MISSING` | 仓库内没有可用载体；"缺什么"列给出 ≤2 行最小可行夹具 |
| `NEEDS_REAL_JBR` | 机制依赖**增强重定义 / VM 层行为**（`AllowEnhancedClassRedefinition` 下的槽位、VM 级崩溃、C1/C2 折叠），纯 JVM 造不出 |
| `UNVERIFIED` | 本审计无法确证（无源码/无夹具/无读数），不冒充 `MISSING` |

**证据校验机制**：`plan.tsv` 每行的 `evidence` 列是 `PATH#Symbol`（`;` 分隔）。`check.sh` 逐行验证
① 状态∈五枚举；② 每个 PATH 在仓库内真实存在；③ `EXISTING` 行至少一个 Symbol，且该 Symbol 以
`方法名(` 或整词形式出现在该载体里（防止截断名/凭空名蒙混）；④ 数据行数 = 表头 `# COUNT 74`。
**本表通过**：`PLAN AUDIT OK`，实测 `rows=74 declared=74`、`EXISTING=25 MISSING=13 NEEDS_REAL_JBR=2 PARTIAL=34 UNVERIFIED=0`（读数原样取自 `bash tests/adversarial/plan-audit/check.sh` 的输出，不手算；换版本重跑后同步改这一行）。

## 2. 七方向大表（74 行）

**「未真机验证」标记**：`plan.tsv` 的 `env` 列另有一个显式标记 `JBR [未真机验证]`，表示该条目只在裸 JVM（自建
Mixin 宿服务，无 Fabric/Forge 真机）上测过，不代表结论错误。当前有 **2** 条：`MX-X02`、`MX-INV-3`
（后者另有拒绝面在裸 JVM 构造不出来的缺口，见 [`docs/status.md`](../status.md) 风险 41）。该标记不参与
`check.sh` 的判定（它只校验 7 列与 `status` 枚举）。`不死分支`（PR #118 的重复 `else if`）在表里没有对应行，
它是缺陷修复，记录在 `docs/battles/` 与 `CHANGELOG.md`。风险 42 的影响面清单见
[`docs/adversarial/14-dangling0-inventory.md`](../adversarial/14-dangling0-inventory.md)。

计数：`EXISTING=25`、`PARTIAL=34`、`MISSING=13`、`NEEDS_REAL_JBR=2`、`UNVERIFIED=0`（合计 74 行，与 `plan.tsv` 的 `# COUNT 74` 同口径；数字取自 `check.sh` 的实测输出，不手算）。

> `env` 列：`stock`＝标准 HotSpot 即可；`JBR`＝需要增强重定义运行时；`real`＝需要真实游戏/服务端。
> 一行同时有 stock 与 JBR 证据时以缺口所需环境为准。

| 编号 | 攻击内容 | 状态 | 证据（载体内符号） | 缺什么 / 备注 | env |
|:--|:--|:--|:--|:--|:--|
| IF-X01 | 依赖拓扑：批次内 A 依赖 B 的初始化结果时，补丁顺序/可见性正确 | **PARTIAL** | `InitFixBatchLoopTest.java#batchFailureIsolatesBadInstancesRespectsBudgetAndPropagatesFatalLinkageError`<br>`InitFixBatchLoopTest.java#batchMethodUpdatesInstancesWithExactStatsAndPreservesForceAndSelfScope` | 只覆盖同一批次内逐实例隔离与统计口径，没有“A 的初值依赖 B 先补”的有向拓扑夹具；依赖链目前由 closure 静态分析保证，无运行期终局断言 | stock |
| IF-X02 | 多 RETURN 构造器：每个 return 路径都注入补丁 | **PARTIAL** | `InitFixUnexpressibleInitTest.java#missingInitializerInConstructorsIsNotTreatedAsUnexpressible` | 断言的是“缺构造器不报 unexpressible”，没有“构造器含 3 个以上 return / 提前 return”时每个出口都注入的终局断言 | stock |
| IF-X03 | 多层继承 + 同名字段遮蔽：补到声明层而不是子类槽位 | **PARTIAL** | `InitializerDriftTest.java#inheritedFieldWithParentReinitGetsDedicatedWarning`<br>`RemovedMemberReadersTest.java#hidingSubclassFieldIsNotAReader` | 遮蔽只在“读者扫描/漂移告警”层被断言；热更后“父类字段被写、子类同名字段不被写”的实例终局无用例（另见 docs/runtime/05 的 JBR 槽位污染边界） | JBR |
| IF-X04 | 子类具名类 + 匿名类混合实例：两类实例都要补到 | **EXISTING** | `InitFixBatchLoopTest.java#fusedBatchGroupUpdatesMultiFieldHostWithExactStatsAndActiveMask`<br>`StageASkeletonTest.java#liveConstructorVariantInitialisesInstancesCreatedInTheWindow` | 批次驱动同时覆盖具名宿主与 fused 组；断言落在实例字段终值 + 统计口径 | stock |
| IF-X05 | 扫描前后创建的实例：扫描后新建的实例也要拿到补丁 | **EXISTING** | `InitFixSnapshotTimingTest.java#instanceCreatedAfterSnapshotIsStillPatched`<br>`StageASkeletonTest.java#newInstancesStayAtDefaultUntilInjectionRuns` | 快照后建实例仍被补；Stage A 窗口内新实例的默认值语义也有断言 | stock |
| IF-X06 | 扫描期并发创建实例（读写竞争） | **EXISTING** | `tests/adversarial/initfix-heap/run.sh`（8 / 32 线程两个档；四个创建阶段 `PRE_A` / `A_BEFORE_SHAPE` / `A_AFTER_SHAPE` / `POST_C` 分别读终局；负对照 `heap-no-trigger`（去触发）与 `heap-bystander`（换无关输入）） | 判定只读对象本身（新增字段值、构造期 `payload`/`id`、Stage C 后新方法体返回值），硬判据为「已发布且已承诺迁移的实例一个都不许漏」；契约按 `StageASkeletonTest#liveConstructorVariantInitialisesInstancesCreatedInTheWindow` 与 `docs/status.md` 风险 6 如实记录（窗口内新实例由新构造器初始化、旧方法体在 Stage C 前读不到新字段），**不**要求"窗口内看不到默认值"。实测 8 线程 9934 条 / 32 线程 43256 条窗口内实例全部迁移；变异（阶段 A 换回惰性骨架）由 `window-noLateInstanceAtDefault` 击杀。边界：单宿主走逐类枚举，批级 `getInstancesBatch` 未被覆盖 | JBR |

| IF-X07 | 中途 LinkageError 的熔断范围（只停当前类 vs 整个批次） | **PARTIAL** | `InitFixBatchLoopTest.java#fusedBatchDriverIsolatesMidLoopFailuresRespectsBudgetAndPropagatesFatalLinkageError` | 批次级熔断有断言；但“LinkageError 熔断后同批其余类是否继续”只到探针方法级，缺少“熔断类后续轮次不再被记账”的终局；另见红图谱 m06：isolatableLinkFailure 的窄判定无测试（docs/testing/01-mutation-red-map.md） | stock |
| IF-X08 | 依赖链中间失败隔离：中间节点失败不得污染上下游 | **PARTIAL** | `InitFixBatchLoopTest.java#batchFailureIsolatesBadInstancesRespectsBudgetAndPropagatesFatalLinkageError` | 隔离在“同批逐实例”层有断言；跨类依赖链（A→B→C 中间失败）无夹具 | stock |
| IF-X09 | 连续多轮初值修改与 FieldLedger 代际 | **EXISTING** | `RemovedFieldDebtTest.java#deletingTheFieldReleasesOnlyItsOwnDebt`<br>`LedgerResetAndBootstrapSlotTest.java#resetClearsForgottenCounters` | 代际台账的“删除即释放本字段债务”与“重置清计数”都有断言；连续多轮由 VCS 探针补充（见 PH-X10） | stock |
| IF-X10 | 同字段多线程竞争 CAS（条件写不得覆盖新值） | **PARTIAL** | `UpdateRefConcurrencyTest.java#testCompositeActionConcurrency`<br>`InitFixBatchLoopTest.java#batchConditionalExpectedWritesAndRecordsReplayStats` | 有并发容器与条件写计数断言；缺少“两个线程同时按旧初值 CAS 打同一字段，只有一个成功、另一个跳过”的终局；红图谱 m05 显示 PENDING 弱键本身无测试（docs/testing/01-mutation-red-map.md）。**该终局的最小夹具载体由 ICAS 批次并行建立**（`tests/adversarial/initfix-cas/`），合流后改判并回填路径 | JBR |
| IF-X11 | `PENDING` 弱键的生命周期（不变量 2：`synchronizedMap(WeakHashMap<Class<?>, PendingPatch>)`，值不得持 `Class<?>` 强引用，5 分钟 TTL 清扫） | **EXISTING** | `tests/adversarial/pending-lifecycle/run.sh#indirect-graph`<br>`tests/adversarial/pending-lifecycle/run.sh#ttl-expired`<br>`tests/adversarial/pending-lifecycle/run.sh#re-registration` | 10 行独立子 JVM：值对象图静态走查（`classEdges`/`loaderEdges`/`hostInstanceEdges` 均 none，含 `ConstantInitSpec.value` 与 `ReplayField.expected/newRaw` 两条间接路径）+ 一次性 Loader 的真实回收（`WeakReference`+`ReferenceQueue`+有界等待，读数 28~35ms；单次 `System.gc()` 不算通过，预算内未确认判 INCONCLUSIVE）；A 类卸载路径与 B 类 TTL 路径分开判；`afterRedefineFailed` 立即注销（0ms）且二次通知幂等；三路并发终止唯一、无死锁；双 Loader 同名类互不影响；两条负对照。变异 M1「到期不记账」/M2「提前清理」分别由 `ttl-expired` / `ttl-live-control` 击杀（`killed=2 survived=0`）。观察：同一 Class 再次注册时被替代补丁的欠账被静默丢弃——`re-registration` 行声明为 red 并附最小修复方案，本批不改 `core/` | stock |
| LA-X01 | 100 个相似 Lambda 中间插入一个：旧 callsite 不得错绑 | **EXISTING** | `LambdaAlignTortureTest.java#appendingLambdaShiftsEveryOldSlot`<br>`LambdaAlignTortureTest.java#multiRoundInsertionKeepsEveryOldSlot` | 插入位移 + 多轮插入后每个旧槽位仍绑旧体的断言；规模为夹具生成而非字面 100 | stock |
| LA-X02 | 100 个相似匿名类重排 | **EXISTING** | `anon-bulk/run.sh#bulk-reorder-t1`<br>`anon-bulk/run.sh#bulk-reorder-modified`<br>`anon-bulk/run.sh#bulk-edit-distinct` | 真实 javac 生成 100 个匿名类 + 真实 JBR 增强重定义；终局 Oracle 是逐个旧存活实例调用**自己的业务方法**报回自己身份（不用类名/映射计数/日志），8 场景 × 3 固定种子 = 24 行、错误映射 0，删除/前插/三轮连排均不串位；变异 M1（注入静默错配）与 M2（跳过重定义）均被击杀。缺口：实例方法、捕获外部状态、嵌套匿名、接口/枚举宿主、Kotlin 匿名对象未覆盖 | JBR |
| LA-X03 | 同形 N 对 N 歧义（多个结构相同候选） | **EXISTING** | `anon-ambiguity/run.sh#analysis`<br>`anon-ambiguity/run.sh#commit`<br>`anon-ambiguity/run.sh#live`<br>`anon-ambiguity/run.sh#naive-ordinal` | 真实 javac 造出 3 个**全证据面不可区分**的候选（`distinct_shapes=1 of 3`、`distinct_hashes=3 of 3`），三层分开判：分析层严格模式拒绝整组并点名“缺唯一证据”、提交层三旧类全成孤儿且新类推到新编号、实例层零次重定义且旧实例跑旧版本；两组对照证明不误拒唯一证据组（2/2 正确配对），`naive-ordinal` 伪双射变异只红一条（`kept=0/3`）⇒“静默对调旧实例实现”这一风险经实测存在。缺口：`LayoutGate` 布局判定、深度 >1 级联树未覆盖 | JBR |
| LA-X04 | 捕获变量类型变更 | **PARTIAL** | `FieldDescriptorMaskTest.java#primitiveTypeChangeStillDistinguished`<br>`LambdaBridgeAlignTest.java#droppingACaptureBuildsABridgeOntoTheNewBody` | 字段描述符层的类型变更区分有断言；Lambda 捕获变量类型变更后的对齐/桥接无专门用例 | JBR |
| LA-X05 | 捕获数量变更 | **EXISTING** | `LambdaBridgeAlignTest.java#droppingACaptureBuildsABridgeOntoTheNewBody`<br>`CellLambdaBatchAlignTest.java#earlierClassInBatchKeepsItsAuthoritativeMapping` | 捕获减少会桥接到新体；“每类各自权威映射不被借用”也有断言 | JBR |
| LA-X06 | 局部类内嵌匿名类连续位移 | **PARTIAL** | `HostAnchorTest.java#nestedLambdaLeafDisambiguation`<br>`AnonRenamePropagationTest.java#aRenumberedClassMustBeInjectedNotLazyLoaded` | 嵌套叶节点消歧与重编号注入有断言；连续多轮位移下的组完整性无用例 | JBR |
| LA-X07 | Lambda + 匿名类同时增删 | **PARTIAL** | `SwitchMapAlignTest.java#c_fieldInitAnonDeleted_switchAdded`<br>`AlignedAnonSlotCompletenessTest.java#everyNewAnonymousClassGetsATargetSlot` | switch-map 维度的混合增删有断言；Lambda 与匿名同批增删的整族提交无断言 | JBR |
| LA-X08 | 同宿主多轮前插/删除 | **EXISTING** | `LambdaAlignTortureTest.java#multiRoundInsertionKeepsEveryOldSlot`<br>`LambdaAlignTortureTest.java#deletedSlotLeavesGhostInsteadOfBeingReused` | 多轮插入 + 删除后槽位不复用（留 ghost）都有断言 | JBR |
| LA-X09 | 宿主方法重命名 | **PARTIAL** | `LambdaAlignTortureTest.java#deserializeLambdaImplNamesFollowRenames`<br>`RemovedMemberReadersTest.java#overriddenMethodRemovalFallsBackToSuperclass` | `$deserializeLambda$` implName 跟随重命名有断言；宿主方法整体改名后匿名类 group 迁移无终局用例 | JBR |
| LA-X10 | 不同 ClassLoader 同名匿名类 | **PARTIAL** | `EphemeralLoaderArbitrationTest.java#predictionCopyMustNotShadowTheLiveClass`<br>`AlignmentMetaEquivalenceTest.java#loaderIsolatesMetadata` | 预测副本不得遮蔽、元数据按 loader 隔离有断言；两家 loader 各自热更同一宿主名下的匿名类并行推进无用例 | JBR |
| TX-X01 | Stage A 成功 + Stage B 失败：整批回滚 | **EXISTING** | `DynamicTwoPhaseRedefineTest.java#addedInitializedFieldRunsStageAThenPatchThenStageC`<br>`BytecodeGateTransactionTest.java#rejectedClassTransactionIsNotCommittedWhileItsSiblingCommits` | Stage A→patch→C 的正常序列与“被拒类不进提交”都有断言 | JBR |
| TX-X02 | Stage B 完成 10% 后失败：已写字段不得留下半完成 | **MISSING** | — | 无“部分字段已写再失败”的夹具。最小夹具：两字段 host，让第二个字段写入抛错，断言第一个字段要么回滚要么被 ledger 记为未补且报告一致 | JBR |
| TX-X03 | Stage C 失败：整批不得提交 | **PARTIAL** | `BytecodeGateTransactionTest.java#emptyTwoPhaseRoundRollsBackInsteadOfCommitting`<br>`VcsCommitGateTest.java#refusesRolledBackBatch` | “空轮/回滚不提交”在驱动层有断言；Stage C 自身的失败路径（redefine 抛错）无端到端用例，见 TX-CRIT | JBR |
| TX-X04 | Stage C 进行中新请求到达：不得交错提交 | **MISSING** | — | 无并发提交夹具。最小夹具：Stage C 阻塞在 redefine 前，另一线程提交新 Changeset，断言第二轮串行等待或显式拒绝，绝不交错 | JBR |
| TX-X05 | 同批 A 类成功、B 类失败 | **EXISTING** | `BytecodeGateTransactionTest.java#rejectedClassTransactionIsNotCommittedWhileItsSiblingCommits`<br>`InitFixBatchLoopTest.java#batchFailureIsolatesBadInstancesRespectsBudgetAndPropagatesFatalLinkageError` | 同批部分成功/部分被拒的提交边界有断言 | JBR |
| TX-X06 | A 依赖 B 且 B 失败：A 必须一起回滚 | **PARTIAL** | `StageAConsistencyTest.java#injectedHostStillChecksLoadedAnon`<br>`StageAConsistencyTest.java#loadedHostMissingFromOkRollsBack` | 宿主/匿名成组回滚有断言（loadedHostMissingFromOkRollsBack）；跨类依赖（A 依赖 B 的初始化）失败后的回滚链无夹具 | JBR |
| TX-X07 | 回滚过程中再异常：不得吞掉原始错误 | **MISSING** | — | 无“回滚路径二次异常”的夹具。最小夹具：注入 rollback 期间的 RuntimeException，断言原始失败原因仍出现在报告里且批未提交 | JBR |
| TX-X08 | VM 级不可恢复错误（InternalError/段错误）后的状态 | **NEEDS_REAL_JBR** | `BytecodeGateTransactionTest.java#emptyRoundRollsBackInsteadOfCommitting` | 纯 JVM 造不出“redefine 走到 VM 崩”的现场：需要 JBR + AllowEnhancedClassRedefinition，且必须子进程隔离观察退出码/hs_err | JBR |
| TX-X09 | 重复提交同一 Changeset（幂等） | **PARTIAL** | `VcsCommitGateTest.java#commitsOnlyWhenTheWholeBatchApplied`<br>`CellPropertyLifecycleTest.java#concurrentStatsAndClearsDoNotThrow` | 提交门判据有断言；同一 Changeset 重复提交的幂等/去重无端到端用例（VCS 层有探针，见 PH-X10） | JBR |
| TX-X10 | 回滚后再提交同一新版本 | **MISSING** | — | 无“回滚→再提交同一版本”的序列夹具。最小夹具：失败一轮后重提同字节，断言链前进恰一代、无重复 seq | JBR |
| TX-CRIT | 核心判据：Stage C 失败后能否区分「旧版本仍可用」与「JVM 已不可信」 | **EXISTING** | `tests/adversarial/txcrit/run.sh`（子进程载体，非 JUnit 符号；8 个场景 + 1 条未知模式自检：`control` / `injected` / `injected-persistent` / `group` / `group-inject` / `group-stuck` / `injected-stuck` 负控 / `real-jvm-reject`） | 四态 `RECOVERABLE`/`POISONED`/`VM_FATAL`/`INCONCLUSIVE` 二选一写死，且每场景分 `stateAtFailure` 与 `finalState` 两轴；**`real-jvm-reject` 曾因模式串不匹配（脚本 `real-jvm-reject` vs 探测端 `realreject`）静默降级为普通热更、产生假阳性 RECOVERABLE，已在 PR #103 修正**：模式名单一来源 + `--list-modes` 一致性断言 + 未知模式一律 `INCONCLUSIVE`，并以"真实 `redefineClasses` 计数 + JVM 拒绝类型/因果链 + Stage A 生效 + 旧体可用 + 台账不动 + 另一类后续合法热更只 +1"为硬判据。见 §4 | JBR |
| MX-X01 | @Inject 方法增删 | **PARTIAL** | `MixinMemberAlignTest.java#methodOrderMatchesBaselineAndNewMembersGoLast`<br>`MixinMemberAlignTest.java#generatedNamesAreMappedBackAndCallSitesRewrite` | 成员顺序与生成名映射有断言；@Inject 增删后的注入点集合正确性依赖端到端探针（mixinProbe），单测层未断言注入点 | JBR |
| MX-X02 | `@At` 注入点变更 | **EXISTING** | `tests/adversarial/mixin-at/run.sh#at-changed-body-same`<br>`tests/adversarial/mixin-at/run.sh#host-service` | 真实 sponge Mixin 0.8.5 织入（离线自建 MixinService shim），`@At` 由 Mixin 自己的 `MixinTransformer` 解析，热更走生产入口 `MixinReWeaver.reweave` + `reload` + `redefineClasses`；v1 `enter;body;exit;handler@RETURN;` → v2 `handler@HEAD;enter;body;exit;`，每调用恰好 1 次、旧位置消失、方法体值不变；四组对照含「只改体不改点」与「去掉 mixin 次数为 0」；变异 2/2 击杀。边界（测试基础设施边界，非产品缺陷）见 `docs/status.md` 风险 40 | JBR |
| MX-X03 | @Unique 成员增删 | **PARTIAL** | `MixinMemberAlignTest.java#modifiedBodyIsKeptNotReverted`<br>`MixinMemberAlignTest.java#reorderedInputWithoutRenameStillGetsOrdered` | @Unique 与目标类缓存字段同址的风险由布局门兜底；@Unique 自身增删无专门用例 | JBR |
| MX-X04 | Mixin 类删除 | **PARTIAL** | `MixinConfigDiffTest.java#incompleteArrayIsRejectedInsteadOfTreatedAsEmpty`<br>`MixinClassInfoSyncTest.java#degradesToAnEmptyTokenWhenTheTransformerHasNoProcessor` | 配置差分的“不完整当空”有断言；Mixin 类被删除后目标类是否被回退/保留旧体无终局用例 | JBR |
| MX-X05 | mixins.json 变更 | **EXISTING** | `MixinConfigDiffTest.java#parsesCommonMixinsArray`<br>`MixinConfigDiffTest.java#missingKeyMeansEmptyArray` | 配置解析与缺键语义有断言 | stock |
| MX-X06 | Mixin 内部类新增 | **EXISTING** | `MixinInnerClassHotSwapTest.java#collectsOnlyTheMixinsOwnInnerClasses`<br>`MixinInnerClassHotSwapTest.java#unknownSyntheticClassIsNeverShortCircuited` | 只收集自己的内部类、未知合成类不短路，均有断言 | JBR |
| MX-X07 | 匿名类捕获变量变更（Mixin 生成的匿名类） | **PARTIAL** | `LambdaBridgeAlignTest.java#droppingACaptureBuildsABridgeOntoTheNewBody`<br>`MixinSyntheticGateTest.java#rejectsCandidateThatDropsAnAlreadyLoadedConstructor` | 捕获减少的桥接与“丢捕获即拒绝”两侧各有断言；Mixin 生成匿名类的捕获变更端到端无用例；红图谱 m11 另证 AnonHostResolver.groupHost 的 adopt 分支无测试 | JBR |
| MX-X08 | 目标类与 Mixin 同批热更 | **EXISTING** | `MixinHotSwapWiringTest.java#aRejectedSyntheticClassAlsoStopsTheHostTargetRedefine`<br>`MixinHotSwapWiringTest.java#theInnerClassPhaseCountsExecutedThroughTheSameExit` | 合成类被拒时宿主目标一起停，同一出口计数，均有断言 | JBR |
| MX-X09 | 两个 Mixin 同改一个目标类 | **PARTIAL** | `MixinSyntheticGateTest.java#rejectsEveryCandidateOnceTheHostBatchIsBlocked` | 宿主批次被阻塞时全部候选都拒有断言；两个 Mixin 的成员合并顺序与冲突无专门用例 | JBR |
| MX-X10 | Mixin 与 ClassInfo/模板三者一致性（端到端） | **PARTIAL** | `ClassInfoMemberSyncTest.java#newFieldIsAddedToTheStaleClassInfo`<br>`ForgeClassInfoSyncTest.java#syncRunsBeforeReloadSoNewMembersAreVisibleToTheConformCheck` | 模板→ClassInfo 同步有断言；ClassInfo→最终字节码这一段只靠 mixinProbe 端到端，单测层无 | JBR |
| MX-INV-1 | 不变量：注入模板 = ClassInfo = 最终字节码 | **PARTIAL** | `ClassInfoMemberSyncTest.java#addedMembersAreRolledBackWhenReloadIsRejected`<br>`MixinMemberAlignTest.java#methodOrderMatchesBaselineAndNewMembersGoLast` | 两两一致有断言，三者同轮全等的断言缺失（需端到端字节码比对） | JBR |
| MX-INV-2 | 不变量：合成匿名类不安全时宿主不得单独提交 | **EXISTING** | `MixinHotSwapWiringTest.java#aRejectedSyntheticClassAlsoStopsTheHostTargetRedefine`<br>`BytecodeGateTransactionTest.java#rejectedAnonymousClassKeepsItsWholeGroupOutOfTheCommit` | 两条独立用例各断言一次（合成类被拒→宿主不提交；匿名类被拒→整族不提交） | JBR |
| MX-INV-3 | 不变量：拒绝后同会话可正确恢复捕获列表 | **PARTIAL** | `tests/adversarial/mixin-capture` | 载体在同一 JVM/同一会话驱动生产捕获入口（合法基线与捕获列表生命周期实测绿：同字节不重复 redefine、新候选恰好一次 redefine、`bootCount=1`）；**拒绝这一半未覆盖**——裸 JVM 构造不出 Mixin 拒绝面（R2 需平台等价 define；R3 字段路径被墓碑吸收；R3 方法路径 `LAYOUT-READERS dangling=0` 后运行期 `NoSuchMethodError`），见 `docs/status.md` 风险 41/42 | JBR |
| PH-X01 | 父类加字段 + 子类旧 VarHandle | **PARTIAL** | `SuperclassDriftGateTest.java#testDeepInheritanceDrift`<br>`01-offset-and-reflection-cache.md` | 深继承漂移的持有者判据有断言；子类持有的旧 VarHandle 在父类加字段后是否失效，无运行期终局 | JBR |
| PH-X02 | 父类删字段、子类仍读 | **EXISTING** | `RemovedMemberReadersTest.java#readerThroughSubclassOwnerIsFound`<br>`RemovedMemberReadersTest.java#crossBranchInheritanceStillReachesTheDeletedImplementation` | 批次外读者按 owner 向上分派查找，父类删字段的读者能被找到并拒绝 | stock |
| PH-X03 | 父子同名字段（遮蔽） | **PARTIAL** | `RemovedMemberReadersTest.java#hidingSubclassFieldIsNotAReader`<br>`RemovedMemberReadersTest.java#staticFieldAbsorbedBySuperclassIsABenignFallback` | 遮蔽不算读者、静态字段被父类接住属良性回退，有断言；热更后写遮蔽字段的槽位归属无运行期终局（docs/runtime/05） | JBR |
| PH-X04 | 多层继承同时加字段 | **PARTIAL** | `SuperclassDriftGateTest.java#testBaseSelfFieldsNotMistaken`<br>`SuperclassDriftGateTest.java#testExactHolderRejected` | 持有者判据覆盖多层；同轮多类各加字段的布局重排无端到端终局 | JBR |
| PH-X05 | 第三方反射缓存提前初始化 | **PARTIAL** | `InventedSlotScopeTest.java#productionWriteAndReceiptKeepEachLoadersInventedNames`<br>`01-offset-and-reflection-cache.md` | invented slot 作用域有断言；第三方框架（如 Gson/ASM）在热更前缓存 Field 的情形无夹具 | JBR |
| PH-X06 | 热更后复用旧 Field 对象 | **PARTIAL** | `InventedSlotScopeTest.java#receiptWithoutPendingDoesNotWipeAnotherLoadersNames` | 旧名字不被错误清除有断言；旧 Field 对象读新布局的终局无用例 | JBR |
| PH-X07 | 多 ClassLoader 同名父类 | **PARTIAL** | `EphemeralLoaderArbitrationTest.java#genuineChildLoaderStillWins`<br>`AlignmentMetaEquivalenceTest.java#loaderIsolatesMetadata` | loader 仲裁与元数据隔离有断言；同名父类在两 loader 下同时热更的布局漂移无用例 | JBR |
| PH-X08 | 结构变化后序列化往返（Phase 0 归因） | **EXISTING** | `serialization-triage/run.sh#x03-same-ois`<br>`docs/serialization/01-ph-x08-phase0-triage.md` | raw（裸 `redefineClasses`）与 remold 两路逐条同判：热更前已解析类描述符的流读出 `tag=null` + 新字段为压缩引用垃圾值，同 JVM 新建流干净、描述符未解析的流正常 ⇒ 归因 JDK 流级描述符而非 Remold；`--strict` 把边界钉成声明值 | JBR |
| PH-X08b | 结构变化后序列化往返（Phase 1~4：缓解与支持范围） | **MISSING** | — | Phase 0 只做归因与边界钉住，缓解侧仍是空白（本阶段禁止 ObjectStreamClass 缓存清理、禁止扩大支持范围）；下一步需先定义“陈旧流不得复用”的可检测条件，再谈告警/拒绝 | JBR |
| PH-X09 | 删除成员但批次外常量池读者 | **EXISTING** | `RemovedMemberReadersTest.java#compileTimeConstantsLeaveNoFieldrefInReaders`<br>`RemovedMemberReadersTest.java#interfaceFieldHijackIsIncompatibleAccess` | 编译期常量不留 fieldref、接口字段劫持判为 ICCE，均有断言 | stock |
| PH-X10 | LayoutPredictor 与真机交叉比对 | **PARTIAL** | `README.md`<br>`DerivedDataEquivalenceTest.java#cacheOnOffProduceIdenticalBytesAndResults` | 缓存开关等价性有断言；预测布局与真机偏移的交叉比对只在 runtimecache 探针（手动跑），门禁内无 | JBR |
| EN-X01 | Enum 顺序变更必须拒绝 | **PARTIAL** | `EnumAlignmentGateWiringTest.java#reorderedEnumConstantsSurviveMixinMemberAlignment`<br>`04-enum-constant-append-infeasibility.md` | 对齐层不许把重排洗白有断言；`docs/runtime/04` 已定性“追加常量不可行”，但“顺序变更整类拒绝”的端到端（含旧 ordinal 读）无夹具 | JBR |
| EN-X02 | 常量集合变更必须拒绝 | **PARTIAL** | `EnumAlignmentGateWiringTest.java#prependedEnumConstantSurvivesMixinMemberAlignment`<br>`04-enum-constant-append-infeasibility.md` | 前插常量不被洗白有断言；集合增删后旧 ordinal 调用方行为无终局断言 | JBR |
| EN-X03 | Mixin 对齐不得绕过 Enum 安全门 | **EXISTING** | `EnumAlignmentGateWiringTest.java#bodyOnlyEnumChangeIsNotDisturbedByAlignment`<br>`EnumAlignmentGateWiringTest.java#plainEnumIsNotTreatedAsMixinTarget` | body-only 枚举不被当作 Mixin 目标、普通枚举不受对齐影响，均有断言 | stock |
| EN-X04 | 静态初值变更不得误报重置 | **PARTIAL** | `InitializerDriftTest.java#staticFieldIsNotCovered`<br>`InitializerDriftTest.java#unchangedEmitsNoWarn` | 静态字段不进漂移告警、不变不告警有断言；静态初值真的变了之后的语义（重放 vs 保留）无端到端 | JBR |
| EN-X05 | @RemoldReinit 覆盖范围（含 static） | **EXISTING** | `TwoPhaseGuardTest.java#staticReinitOfExistingFieldRequiresTwoPhase`<br>`ScopeReinitTest.java#annotationScopeElementDefaultsToIncludeSubclasses` | 静态重初始化必须两阶段、作用域默认含子类，均有断言 | JBR |
| EN-X06 | C1·C2 折叠静态常量读者：Stock HotSpot 与 Enhanced JBR 分别验证 | **NEEDS_REAL_JBR** | `03-jbr-dcevm-jit-drain-tail-latency.md` | 编译器折叠是 VM 行为：标准 HotSpot 与 JBR 在“已折叠读者是否看到新值”上结论不同，纯 JVM 单测无法覆盖；需要两套运行时各跑一次 static-rewrite 探针 | stock+JBR |
| EN-X07 | Lambda 重映射后旧调用路径不得错绑 | **EXISTING** | `LambdaAlignTortureTest.java#oldCallsitesKeepTheirOwnBodyAcrossEdits`<br>`LambdaAlignTortureTest.java#checkerDetectsSwappedBodies` | 旧 callsite 绑旧体 + 反向检查器能发现错绑，均有断言 | JBR |
| RE-X01 | Fabric/Quilt 加载器下热更 | **PARTIAL** | `ForgePluginTest.java#testModLauncherMixinBridgePassThrough`<br>`status.md` | 插件层有单测；真实 Fabric/Quilt 服务端跑热更无自动化载体（只有手动 E2E 记录） | real |
| RE-X02 | Forge/NeoForge 加载器下热更 | **PARTIAL** | `ForgePluginTest.java#testPluginNamesAndServiceLoader`<br>`ForgeClassInfoSyncTest.java#syncRunsBeforeReloadSoNewMembersAreVisibleToTheConformCheck` | ServiceLoader 接线与 ClassInfo 同步有断言；真实 Forge/NeoForge 端到端无自动化 | real |
| RE-X03 | Mindustry/Arc 引擎下热更 | **MISSING** | — | 无自动化载体（`.sources/mindustry` 只在调研期使用）。最小可行：Arc 插件 + 一个 Mod 的 headless 启动脚本，断言一次热更后实体行为变化 | real |
| RE-X04 | 无头服务端长期：100 实体持续更新 | **MISSING** | — | 无该形态夹具；最接近的是 soak 探针（纯 JVM 合成负载），不是实体循环 | real |
| RE-X05 | 监听器注册/注销后热更 | **MISSING** | — | 无夹具；需要引擎事件总线语义，纯 JVM 造不出 | real |
| RE-X06 | GUI 打开时改 UI 类 | **MISSING** | — | 无夹具；需要真实客户端渲染线程（无头服务端不覆盖） | real |
| RE-X07 | 进出世界（维度/存档切换）时热更 | **MISSING** | — | 无夹具；需要世界生命周期事件 | real |
| RE-X08 | 保存世界时热更 | **MISSING** | — | 无夹具；需要存档序列化与热更并发 | real |
| RE-X09 | 多模组同改一个类 | **MISSING** | — | 无夹具；需要两个模组的 Mixin 争用同一目标（与 MX-X09 的单测边界不同） | real |
| RE-X10 | 1000 轮连续热更 | **PARTIAL** | `README.md`<br>`CellPropertyLifecycleTest.java#pruneDropsDeadElementOrCallbackEntries` | soak 探针提供多轮读数（手动），但没有 1000 轮的门禁内断言；docs/adversarial/02-gap-backlog.md #10 已登记 30→300 轮缺口 | JBR |
| RE-X11 | 资源加载失败（模型/纹理缺失）时热更 | **MISSING** | — | 无夹具；需要引擎资源管理器 | real |

## 3. 优先级路线图

只列**有缺口且值得先做**的项；已 `EXISTING` 的不再排。

### P0（用户点名五项）

| 方向 | 先做的项 | 为什么先做（1 行） | 验收口径（1 行） | 环境 |
|:--|:--|:--|:--|:--|
| 两阶段事务 | `TX-X02`（`TX-CRIT` 已有子进程载体，见 §4） | "Stage C 失败后旧版本还能不能用"直接决定用户该不该重启；`TX-CRIT` 已给出四态判据，剩余缺口是"批量里部分类失败、部分类成功"的组合态 | 子进程内制造 Stage C 失败，断言"行为终局 + 后续合法热更成功"或"进程已死"，二者必须显式二选一 | JBR |
| InitFix 并发 | `IF-X06`、`IF-X10` | 扫描期并发建实例与同字段 CAS 竞争是静默写错值的两条入口，现有用例全是单线程 | N 线程边热更边 new/读，断言无半初始化值；两线程同字段 CAS 只有一个成功 | JBR |
| 拓扑 | `LA-X02`、`LA-X03`、`LA-X10` | 百级重排/同形歧义/双 loader 是"错对齐"最容易发生且最难复现的三格 | 百级规模重排后每个旧槽位仍绑旧体；歧义时整族拒绝而非伪造双射 | JBR |
| Mixin | `MX-X02`、`MX-INV-1`、`MX-INV-3` | `@At` 变更与三者一致性是 Mixin 特有的静默错注入来源 | 改注入点后旧调用点按新注入点生效一次；模板=ClassInfo=字节码同轮全等；拒绝后同会话可恢复 | JBR |
| 物理布局 | `PH-X08`、`PH-X01`、`PH-X05` | 序列化往返与旧 VarHandle/反射缓存是"结构变了但读者还拿旧句柄"的典型 | 序列化→加字段→反序列化的新字段终值三选一写死；旧句柄在父类加字段后要么失效要么读到新槽位 | JBR |

### P1（JIT/Enum 与真实环境）

| 方向 | 先做的项 | 为什么先做（1 行） | 验收口径（1 行） | 环境 |
|:--|:--|:--|:--|:--|
| Enum/静态/JIT | `EN-X06`、`EN-X01` | 折叠读者在 stock 与 JBR 上结论不同，任何单运行时结论都会误导发布判断 | 两套运行时各跑一次 static-rewrite：stock 断言拒绝、JBR 断言读者看到新值 | stock + JBR |
| 真实环境 | `RE-X04`、`RE-X01`、`RE-X02` | 实体循环与加载器差异是"探针绿、真机坏"的主要成分 | headless 服务端起 100 实体持续更新并热更，断言行为变化且无异常退出 | real |

## 4. 三条最危险问题的真机验证方案

1. **Stage C 失败后的真实状态（`TX-CRIT`）**
   载体是 `tests/adversarial/txcrit/`（`run.sh`，每个场景一个真实 JBR 子进程）。**故障源必须是两种，不许混算**：
   - **(a) 边界注入**：`TwoPhaseCoordinator.RedefineOperation` 是包可见的测试缝，默认 `null`（生产路径原样调
     `Instrumentation.redefineClasses`）。子进程用 `-Dremold.test.stageCInjectedFailure=<fqcn>` 武装，
     在 Stage C **调用边界**抛 JVM 自己也会抛的 `UnmodifiableClassException`。它只能证明 **Remold 的事务记账**，
     **不能**证明 JBR 真实拒绝重定义时的行为。
   - **(b) 真实 JVM 拒绝**：必须由 JVM 自己抛出。**实测更正**：删方法在 JBR 21 + 增强重定义下**被接受**
     （`changed=1 applied=1`），父类/接口变更会先被 Remold 门禁拒掉（`HIERARCHY-CHANGED`），返回类型不匹配的
     方法体也被接受；目前唯一稳定可得且在 Stage C 发生的拒绝是**去掉具体方法的 `Code` 属性**
     （JVM 内部异常缓冲区 `ClassFormatError: Absent Code attribute ...`，对上层抛 `java.lang.InternalError`）。
     该拒绝触发会话级熔断（该类需重启），故"后续合法热更成功"必须**在另一个类**上证明。
   **已废弃的错误做法（写在这里是为了不再有人照抄）**：把方法体换成"抛 `LinkageError` 的字节"**不是** redefine 失败——
   JVM 会**成功安装**这个体，异常发生在**下一次调用**里，既没有失败回滚，也没有 Stage C 失败语义，用它当注入只能得到假证据。
   观测落在四态之一，且状态表必须分列 `injected` / `real-jvm-reject`：
   `RECOVERABLE`（全部行为判据通过 + 之后一次合法热更成功）/ `POISONED`（进程还活着但一致性不可证 ⇒ 需要重启）/
   `VM_FATAL`（JVM/子进程已死，保留 `hs_err`）/ `INCONCLUSIVE`（载体无法判定，**永远不算绿**）。
   **无 `hs_err` 不等于 JVM 可信**。判据是行为终局（哪个体在跑、补丁值是否留存、已提交源码基线是否推进、
   台账是否只前进一次、后续合法热更是否落地），不是 `PatchReport` 文本、不是异常类型、不是进程存活。
   另：Stage C 失败后的状态叫 **Stage-A-consistent**（A 阶段新结构 + B 阶段字段补丁已生效），
   **不是**"回滚到 V1"。
2. **匿名类错误对齐（`LA-X02`/`LA-X03`）**
   载体：`tests/adversarial/anon-bulk`（百级重排，8 场景 × 3 固定种子）与 `tests/adversarial/anon-ambiguity`
   （同形 N 对 N 歧义，分析/提交/实例三层分开判）。夹具由**真实 javac** 编译生成：同一宿主方法内 100 个结构
   相同的匿名类，V2 重排声明顺序、并按需改子集方法体 / 前插 / 删除。
   判据落在**行为**：每个在热更前就存在的实例调用**自己的业务方法**（`Probe.tag()` / `kind()`）报回自己身份，
   期望值只从生成源码推导，**不从 `renameMap` / `AlignmentStats` / 日志推导**——把对齐器的决定当期望值会让
   任意映射自我证明。歧义组必须整族拒绝而不是"猜一个"；"改体 + 重排"里不可证的部分只能成为孤儿，
   旧实例继续跑旧体，这对实例而言等于热更不生效（残余风险见 [`docs/status.md`](../status.md) 风险 37）。
3. **JBR 槽位污染（`PH-X03`/`PH-X01`）**
   夹具：父类 V1 无字段 → V2 加 `long`，子类与父类有同名字段；热更后分别读子类实例的父/子字段。
   判据：读到的是**父类新槽位**且子类字段未被覆盖；配合 `docs/runtime/05` 记录的 JBR 行为做正交对照（Plain JBR 消融一次，证明差异来自 enhanced 路径）。

## 5. 明确不做

| 项 | 理由 |
|:--|:--|
| Enum 常量追加的热更支持（`EN-X01`/`EN-X02` 的"实现"） | 已定性不可行（[`docs/runtime/04`](../runtime/04-enum-constant-append-infeasibility.md)）；本计划只要求"拒绝 + 旧 ordinal 行为可解释"，不要求支持 |
| `ConstantCallSite.setTarget` 的"修复" | JVMS 契约本身禁止，不是缺陷（[`01-oracle-contract.md`](../adversarial/01-oracle-contract.md) §10） |
| Android ART / `$extras` 扩展槽 | 独立子项目（Engine II），不在本计划范围 |
| 已 JIT 折叠的 `static final` 读者在非 enhanced 运行时"看到新值" | fail-closed 边界，见 `docs/status.md` 风险 34；`EN-X06` 只做读数对照，不做"修复" |
| 以"删掉不覆盖的测试"提升通过率 | 上一轮红图谱已给出 survived 清单，正确的动作是**补**用例，不是删 |

## 6. 与上一轮红图谱的衔接

[`01-mutation-red-map.md`](01-mutation-red-map.md) 的 5 条 survived 已逐条落到本表对应行：`PENDING` 弱键 → `IF-X10`；
`isolatableLinkFailure` 窄判定 → `IF-X07`；`afterRedefineFailed` → `IF-X09`/`TX-X07` 的缺口说明；
`AnonHostResolver.groupHost` adopt 分支 → `MX-X07`；`METHOD_HASH_CACHE` 弱键 → `PH-X06` 的同族缺口。

## 7. 载体索引

- IF-X10（同字段条件 CAS 竞争）：载体 [`tests/adversarial/initfix-cas/`](../../tests/adversarial/initfix-cas/)，
  入口 `bash tests/adversarial/initfix-cas/run.sh --strict`。它只回答"条件写与业务写在同一字段上竞争时的终局"，
  判据落在已发布实例的字段值；PENDING 弱键生命周期缺口仍归本表 `IF-X10` 备注里那条独立缺口，不由该载体覆盖。
