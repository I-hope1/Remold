# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

- **Fixed（`runRemold` 启动失败）**：`runRemold` 不再在 `taskGraph.whenReady` 阶段改写已 final 的 `javaLauncher`（报错 `property 'javaLauncher' is final`）；解析到的 `executable` 改为在任务配置阶段设置，自定义 JBR 不会与 toolchain launcher 冲突。

- **Fixed（IDEA 路径可移植化）**：Unix 上不再将仅大小写不同的兄弟目录误替换为 `$PROJECT_DIR$`。

- **Fixed（字节码来源诊断）**：来源异常的 cause 链成环时停止遍历，继续查询后续来源；诊断异常也不会中断查询。

- **Fixed（不完整的 InitFix 报告）**：仅包含失败或放弃字段的统计也算可观察活动，避免报告和 Toast 被静默丢弃。

- **Fixed（Shell 启动脚本路径）**：工作目录和 Java 可执行文件路径使用 Shell 字面量引用，保留路径中的引号和变量符号。

- **Fixed（初始扫描归档扩展名）**：`AgentWatchCoordinator.initializeAgentState` 扫描监听目录时按 `Locale.ROOT` 忽略 `.jar` / `.zip` / `.class` 大小写并过滤非普通文件，与实时监听及构建触发扫描保持一致。

- **Fixed（监听归档扩展名）**：显式传入的 `.JAR` / `.ZIP` 文件现在与目录监听一致，按不区分大小写的扩展名注册。

- **Fixed（缓存清理）**：`cleanRemoldCache` 现在也会删除悬空的项目缓存符号链接，不会跟随链接删除外部目标。

- **Fixed（监听路径解析）**：跳过格式非法的单个路径，继续注册同一参数中的有效目录与 jar。

- **Fixed（重叠目录下的 jar 类路径）**：按最具体的监听根生成 jar 类的虚拟路径，避免父目录先注册时错误推断加载器。

- **Fixed（文件监听事件溢出）**：普通 class/资源/jar watcher 收到 OVERFLOW 后重新注册目录并扫描现有文件，避免丢失的文件变更和新子目录永久漏报。

- **Fixed（旧入口热更摘要）**：未提供变更集时，摘要仍按类名去重并忽略空定义，避免重复计数或将空定义报告为成功。

- **Fixed（Fabric 标准 Gradle 输出目录分组）**：`build/classes/<language>/<sourceSet>` 与 `build/resources/<sourceSet>` 原先按不同父目录划分，可能不生成 class path group，或把同语言的不同 source set 错分到同组。现在标准布局按 build 目录和 source set 归组，保留原有非标准目录与既有配置处理。

- **Fixed（IDEA 空 JVM 参数项同步）**：Loom 的 Application/Gradle 运行配置以仅含 `name` 的自闭合 `<option>` 表示空 VM 参数时，原同步逻辑会跳过该项。现在按空参数合并并写入配置，保留既有显式空值、Gradle 任务列表与重复同步幂等性。

- **Fixed（Gradle 配置快照别名）**：`RemoldResolvedConfig` 的监听目录、JVM 参数和程序参数此前只包装不可修改视图，调用方修改原列表仍会改变已解析配置。现在构造时复制列表并保留既有不可修改视图，避免缓存快照被后续修改污染。

- **Fixed（构建完成扫描期间文件消失）**：构建 clean 与 marker 扫描重叠时，`Files.walk` 的惰性遍历可能因已枚举的文件消失抛出 `UncheckedIOException`，中断本次扫描。改用文件树 visitor 跳过消失的条目，继续收集同目录剩余文件、后续 watch 根和直接监听的 jar，保持 mtime、忽略谓词及根级归档规则。

- **Fixed（MC Toast 绘制异常隔离）**：宿主绘制回调在 Toast 入队之后执行，反射绘制失败此前会从代理回调传播到宿主渲染线程。现在隐藏本次绘制失败的卡片、最多告警一次，后续热更批次仍可刷新并重新绘制。

- **Fixed（MC Toast 值类型重放摘要）**：批次报告已提供值类型重放的成功、跳过、失败、拒绝计数，但 Toast 此前忽略这些字段，仅有重放活动时显示 `InitFix: 0 fields`。现优先显示重放结果，保留普通修补摘要与三行上限。

- **Fixed（UI 源码片段窗口）**：将上下文设为很大的行数（如 `Integer.MAX_VALUE` 查看整份源码）时，目标行与上下文相加发生整数溢出，导致有效源码返回空窗口。现在先以 long 计算上界再按文件行数夹取，普通窗口和过期行号提示保持不变。

- **Fixed（独立启动参数文件换行）**：`remold.args` 的 JVM 参数和程序参数含换行或回车时，原先直接写入引号内仍会被 Java launcher 分成多个参数，甚至使 JVM 启动失败。改为 Java 参数文件的转义形式，保持空白字符及字面反斜杠。

- **Fixed（构建完成 marker 独立写入）**：独立 Gradle writer 的进程内序号可能重复，导致同毫秒构建使用相同去重键，并争用同名临时文件。现在每次构建使用随机 ID 后缀及独占创建的同目录临时文件，保留原子替换与失败告警。

- **Fixed（IDEA 运行配置参数中的空白字符）**：JVM 与程序参数中的换行、制表符和回车此前直接写入 XML 属性，被 XML 解析器归一化为空格；现在写为数字字符引用，保持原参数内容以及 Loom 同步的幂等性。

- **Fixed（LongObjectMap 无效扩容）**：映射达到负载阈值时，更新已有键、命中 `computeIfAbsent` 或计算返回 null 此前也会重排槽位并扩容；现在只在实际插入新值时做容量检查，保留正常插入的扩容及墓碑处理。

- **Fixed（派生缓存超大项淘汰）**：单个派生结果估算大小超过整个缓存字节预算时，先前仍入缓存并触发 LRU，最终连自身都被淘汰且冲掉可复用条目。现在直接返回派生值、不接纳超大项；正常可接纳项仍按双预算 LRU 淘汰。
- **Fixed（并发字节码来源注册）**：`BytecodeSources.register` 原先分开检查与添加，同一来源并发注册时可能重复登记，单次注销后仍可查询到该来源。改为原子的 `addIfAbsent`，保持登记幂等性与原有顺序。
- **Fixed（Locale 无关的测试与构建判定）**：统一剩余测试/探针中的平台、工具名称及固定标识符大小写归一化为 `Locale.ROOT`，避免土耳其语等默认 Locale 导致路径或测试结果误判；统一 Locale 引用风格。保留刻意依赖默认 Locale 的测试夹具。
- **Fixed（手动热更后调度线程空转）**：手动 `triggerHotswap()` 先清防抖状态、解压 jar，之后才取队列；
  期间到达的文件事件被这一轮收走，防抖标记却留了下来。到期后队列为空，`triggerDueHotswap` 既不处理也
  不清标记，于是以 0 延迟反复重挂，直到同一条流再来事件。现在到期但队列为空时直接清除该流标记。

- **Fixed（防抖批次漏发 jar 内资源通知）**：防抖路径先取资源队列、后解压 jar，解压出的资源又不经过
  `DebounceWindow.onAsset`，会一直滞留到下一个资源事件或手动热更。现在随同一批次通知插件。注意
  jar 每次解压都包含其中全部资源（与手动路径一致），不只是改动过的条目。

- **Fixed（agent jar 结构校验漏检 `Premain-Class`）**：Gradle 插件用 `-javaagent` 启动 agent，读的是
  `Premain-Class`，但结构校验此前只取 `Agent-Class`（缺失时才回退 `Premain-Class`）。只剩
  `Agent-Class`、或 `Premain-Class` 仍指向旧入口的 jar 都能通过校验；空白 `Agent-Class` 还会把合法的
  `Premain-Class` 一起掩盖。现在分别校验两个已声明属性、把空白值按未声明处理，并明确拒绝缺少
  `Premain-Class` 的 jar。

- **Fixed（agent 侧默认 Locale 泄漏）**：`-Dremold.build_mode` 初值、`agentArgs` 的 `build_mode=`
  解析与插件名/类名匹配此前直接调用默认 Locale 的 `toLowerCase()`。土耳其语等 Locale 会把 `I` 折成
  无点 `ı`，使 `build_mode=IDEA` 得到 `ıdea`、`-Dremold.plugins=INITFIX` 匹配不到 `initfix`。
  现在统一走 `Locale.ROOT`（`RemoldAgent.setBuildMode` / `RemoldAgentBootstrap.pluginMatchKey`）。

- **Fixed（Gradle 插件下载缓存）**：agent / 插件 jar 此前直接写入缓存的最终路径，连接提前关闭（JDK
  静默返回 EOF）或构建被中断时会留下半截文件，之后仅凭"大于 1 KiB"一直复用。现在先写同目录临时
  文件，长度与 zip 结构校验通过后再移入；缓存中已损坏的 jar 会重新解析/下载。

- **Fixed（Idea 运行配置 `$PROJECT_DIR$` 折叠下标错位）**：`IdeaRunConfigGenerator.makePortable` 先用
  `toLowerCase()` 得到副本，再拿副本上的 `indexOf` 下标去切原串；Unicode 小写折叠会改变长度
  （U+0130 折叠成两个码元），下标错位后生成的运行配置会带上根路径残尾，而且 `toLowerCase()` 还依赖
  默认 Locale。现改为与 `makePortableArgument` 一致的、长度不变的 `regionMatches` 匹配。

- **Fixed（Arc 音效/音乐键名与重载提示）**：`SoundReloader.soundName` / `MusicReloader.musicName` 同样用
  折叠副本下标切原串，路径目录名含 U+0130 时键名被截错（`shoot` → `hoot`）；汇总日志里命中实例但全部重载
  失败时会落到 `No loaded sound/music matched`，`failed > 0` 的失败汇总永远打不出来。另外
  `BundleReloader` 重载多语言不再泄漏 `fi.reader("UTF-8")` 的文件句柄，`ArcAssetReloader` 类注释不再把
  着色器与音乐列为“无法原位处理”。

- **Fixed（残留 JAR 隔离误伤依赖模组）**：监听目录里没有模组元数据时，`ModJarInspector` 会取 agent
  classpath 上第一个 `fabric.mod.json` / `mods.toml`，它可能来自依赖 JAR，进而把该依赖在 `run/mods`
  的 JAR 改名为 `.remold-disabled`，并漏掉当前工程真正的残留制品。classpath 兜底现在只读散装目录
  （`file:` URL）里的元数据，找不到则不隔离任何文件。

- **Fixed（调试开关）**：`RemoldAgent.DEBUG` 此前只读环境变量 `remold.agent.debug`，脚本里写的
  `-Dremold.agent.debug=...` 被静默忽略（`tests/adversarial/initfix-batch/run.sh` 即此写法）。
  现改为系统属性优先，环境变量（`remold.agent.debug` / `REMOLD_AGENT_DEBUG`）回退，与其它开关一致。

- **Fixed（嵌套匿名类事务）**：同一匿名类也可能是另一组匿名类的宿主；两阶段重定义守卫、
  Stage A / B 中止及逐类降级提交现在按重叠事务的完整关联组传播失败，不再让更深的匿名类
  单独进入后续阶段或提交 pending 对齐字节；无关事务仍正常提交。

- **Fixed（IDEA 运行配置同步）**：`IdeaRunConfigGenerator` 合并 Loom 配置时先做 XML 反转义再按引号
  分词，避免已有的 `&quot;` 被二次转义；含空白的参数写出时加引号；`--add-opens` 等成对选项按
  “选项+值”判重，不再丢失后续的选项名。已被旧版本写坏的 `.idea/runConfigurations` 不会自动修复。

- **Fixed（Lambda 捕获桥）**：常量折叠回溯局部槽时按实际 LOAD 的位置检查 STORE，拒绝读值之后
  的赋值；形参在方法入口已有定义，只有 STORE 到 LOAD 无控制流跳入才可作为常量来源。
  修复重复引用表达式中把后续或条件赋值当成实参初值的问题，保留已证明的直线常量及 DAG 折叠。

- **Fixed（初始同步与自定义迁移，PR #172）**：修复两处热更核心缺陷——① 初始同步磁盘哈希记账时机
  （`core/src/remold/AgentWatchCoordinator.java`）：当磁盘字节与运行期内存字节不一致时，不再在
  重定义完成前提前写入 `fileDiskHashes`，并清除陈旧的匹配哈希（`-1L`），统一交由
  `BatchHotswapExecutor` 在重定义成功后落账；新增 JBR 端到端探针 `InitialSyncProbe`
  （`:tests:initialSyncProbe`）并接入 `.github/workflows/ci.yml` 的 `p05-probe`（JBR 21/25）矩阵。
  ② 内联 `STRICT_SAME_PLAN` 漂移检测（`core/src/remold/ref/migration/MigrationBinder.java`、
  `core/src/remold/ref/migration/CustomMigrationEngine.java`）：通过 `BytecodeNormalFingerprint`
  计算覆盖入口方法、可选 `@RemoldMigrationPrepare`、同类型可达被调方法（含 `invokedynamic`/lambda
  目标）及声明 `reads`/`writes` 的规范化 `inlinePlanFingerprint`，并将编程式计划指纹同步纳入规范化
  `reads`/`writes` 与 `prepareAction` 身份；新增 JBR 21 回归 `CM-X23c`（`AdversarialHardeningProbe`）
  与单测（`CustomMigrationContractTest`）。

- **Added（InitFix T4 `@RemoldInit`）**：按 `docs/initfix/09-hotswapinit-design.md` 实现 `@RemoldInit` 显式逃生口
  （`api/src/remold/annotation/RemoldInit.java`、`core/src/remold/ref/RemoldInitProducers.java`，接线至
  `InitFix` 与 `InitFixRuntimeDriver`）。对 T3 拒绝的候选字段（Kotlin `?.`/`?:`、分支、读配置、跨类调用等）
  通过同名约定 `static T remoldInit_<field>()`（每轮在伴生类静态槽评估一次）或 `static T remoldInit_<field>(Host self)`
  （每实例一次）提供值；只换值来源，不扩展作用域、不复活 T0、不回退切片。复用 `HashSemantics.reachableFrom`
  拦截读取本轮目标字段的成环调用；基本类型要求精确描述符匹配，引用类型允许可赋值子类并插入 `CHECKCAST`；
  支持与 `@RemoldReinit(OVERWRITE)` 组合走 `KIND_FORCE`；运行期异常按字段配额隔离且不写入 `FieldLedger`
  （回写至 `PatchReport.runtimeSkippedFields`）。回归 `RemoldInitTest` 13 用例（覆盖 T1–T14 与无接收者评估失败隔离），
  §5.3 变异检查 3/3 击杀（成环检查 / 签名校验 / 单次评估静态槽）。

- **Added（Custom Migration 与生产主链路集成，PR #168 / #169）**：按
  `docs/initfix/15-custom-migration-design.md` 与 `docs/initfix/16-follow-references-probe-results.md`（`ADR-MIG-1`）
  实现 Stage A 先行两阶段自定义存量实例迁移（`api/src/remold/{annotation,migration}/`、`core/src/remold/ref/migration/`、
  `core/src/remold/CustomMigrationCoordinator.java`），并接入 `DynamicRedefineExecutor`、`BatchHotswapExecutor`、
  `TwoPhaseCoordinator` 与 `InitFix.claimCustomMigrationFields`（同类共存不双写）。支持 `old ∪ new` 兼容骨架、
  每类隔离世代标记 `$remold$migGen$<8-hex>` 3 态提交（防非幂等恢复重复执行）、只读字段级浅快照与乐观重校验、
  `CrossLoaderConflictGate`（跨定义加载器同名冲突预拒 + `-XX:+UseCompactObjectHeaders` 预拒 `JBR-10785`）、
  `HotSwapCircuitBreaker`（全局熔断）、`REDEFINE_SERIAL_LOCK`（`JBR-10900`）与 `RedefineEntryGate.gateOne` 门控；
  生产不采用 JVMTI `FollowReferences`，`core/cpp/tool.cpp` 与 `core/libs/*.so` 保持零改动。PR #169 同步补齐
  `BatchWatcherMigrationProbe`（真实 `FileWatcherService` 多类批次落盘）与 `MigrationMdoStressProbe`（6 轮 C2/MDO
  压测，`JBR-10786`），接入 `.github/workflows/ci.yml` 的 `p05-probe` JBR 21/25 矩阵，并修复三处生产缺陷：
  ① `CrossLoaderConflictGate` 跳过 `LayoutPredictor.isEphemeralLoader` 消除多轮误报；
  ② `TwoPhaseCoordinator` 在 Stage B 中止时恢复逻辑 `oldEffectiveBytes` 支持 Round 2 恢复；
  ③ `StageAMigrationSkeleton` 对跨轮复用同名的 `@RemoldMigration`/`@RemoldMigrationPrepare` 保留新版方法体。

- **Fixed（并发）**：`@OnReload` 的"本轮去重"用进程级静态集合 + 派发前 `clear()` 表达，而 `postToMain` 在 Arc 上装的是异步的
  `arc.Core.app.post`（任务要到下一帧才跑）。于是"本轮开始"作用于派发线程、"是否已经跑过"在执行线程读取，两轮会互相擦除／互相压制：
  第二轮 `clear()` 在第一条任务执行前擦掉键，随后第一轮执行插回的键又把第二轮对同一个类的回调判成"已跑过"，**回调静默不执行**
  （复现：装一个装队列稍后排空的 dispatcher，连续两次 `processAnnotations` 同一类，排空后 `hits` 期望 2 实得 1）。
  同一根因的第二处：外部 JDWP 重定义的 `scheduleDeferredPostRedefine` 走单类入口 `processAnnotationsInternal(clazz)`，该入口**不清空**
  去重状态，于是紧跟一批之后的外部重定义会继承上一批的键，同样被静默压制。修法：去重状态改成**每轮一个对象**
  （`BatchHotswapExecutor.ReloadRound`，由派发方创建、被任务捕获，同一批共享一份、跨轮不共享），单类入口自带新轮；删掉
  `resetReloadInvocationStateForTest()`，原来靠它模拟"同一批父子两趟"的测试改为显式共享一个 round。回归
  `OnReloadQueuedDispatchRoundTest` 2 例（修复前红：`expected: <2> but was: <1>`），变异（把状态改回进程级共享）2/2 击杀；
  真机 `:tests:onReloadJvmStaticProbe` 8/0（JBR 21.0.8）。

- **Fixed**：删除成员时"读者扫描没扫成"被当成"没有读者"，三条路径各自漏掉一层事实——① 批量扫描在
  `uncached > 0` 的提前中止分支返回空 map（`RemovedMemberScanner` 在构造任何 `RemovedMemberScan` 之前就
  `return Map.of()`），把"本轮删过方法"丢了，`LayoutDecisionEngine` 的方法删除分支（只在
  `removedMethods == true` 时触发）因此不响；② 动态单类入口 `decideDynamicLayout` 在类没有 CodeSource
  （运行期生成类）时直接拿 `RemovedMemberScan.NOT_SCANNED`（flagless），同一事实丢失；③ 外部 IDE/JDWP
  通道只判字段布局 + 存活实例，从未构造读者扫描。修法：扫描器把"未完成结果"抽成
  `unscannedResults(...)` 并在所有提前返回点带回 `removedMethods`/`removedStaticFields` 事实；动态入口在
  无磁盘落点时按 diff 事实构造 `unscanned(...)`、其余情况与扫描结果合流；外部通道接入与批量/动态同源的
  读者扫描 + 共享布局判决（含方法删除门），并补上此前缺失的两道拒绝路径——注解成员默认值变更
  （`annotationDefaultGate`）与"新增字段初值切片不可提取"（`[INITFIX-REFUSE]`，与
  `dropUnexpressibleInitClasses` 同判据）。回归：`tests/src/remold/RemovedMemberFactPreservationTest.java`
  （5 用例）与 `tests/src/remold/ExternalChannelGateTest.java`（6 用例）；先在未修复实现上取红基线
  （11 用例中 6 条按预期失败，5 条负对照保持绿），修复后 17 条新增用例与 49 条相邻既有用例全绿；
  6 处变异（中止分支改回 `Map.of()`、动态入口去掉事实合流、外部通道分别关掉注解门/共享判决/REFUSE 门、
  不变量 5 复核忽略新增成员）各自只击杀对应断言。
- **Fixed**：不变量 5 在外部重定义通道上的复核判据原来是"首个非重放补丁任务的**字段名**在运行时类上存在"
  （`getDeclaredField`）——预存字段永远存在，JVM 拒绝本次 redefine 时补丁仍会被套用到旧布局；只有新增字段
  会被发现。改为复核"新类相对旧布局**新增**的成员签名"（`PendingPatch.expectedMembers`，纯字符串，
  不破坏不变量 2/3）：任一新增成员在运行时类上缺失即判 redefine 失败，`warn` + `afterRedefineFailed` + 台账
  记账；无结构新增（纯 `@RemoldReinit`）时保留旧样本字段路径并显式标记 `no-structural-expectation`，
  不静默拒绝。回归：`tests/src/remold/ref/ExternalRedefineProbeTest.java`（3 用例，含两条对照）。
- **Fixed（测试基础设施）**：JUnit 测试数守卫的基线 `hstestMinTests` 从 1249 上调到 1578（2026-12-11 落盘全量
  读数 1561 + 本轮 17 条回归用例），并把 `:tests:verifyTestCount` 加进 CI 快速回归命令（该步骤注释早就声称
  覆盖了它，但命令里没有，`:tests:check` 才是唯一入口）。
- **Fixed（CI）**：`agent-jar-repro` 的证据上传目录写成 `${{ runner.temp }}/jar-repro`，而产出侧写的是
  `${{ env.EVIDENCE }}` = `/tmp/jar-repro`，两者不重合且 `if-no-files-found: warn` 把空上传藏了起来；改为
  `path: ${{ env.EVIDENCE }}` + `if-no-files-found: error`，与 `release.yml` 同口径。新增普通 JUnit 守卫
  `tests/src/remold/CiWiringTest.java`（3 用例：证据路径、`:tests:verifyTestCount` 接线、release 严格上传）。
- **Fixed（文档）**：`docs/status.md` 里同一主题的三行互相矛盾（`synthesizeTypeChangedResetExtracts` 无条件写
  的旧实现行、只检测不写行、`（待回退）`行）收口为唯一准确行；`stamp.built.at` 的"存在"描述按
  `core/build.gradle:166/470` 的禁写事实改为"刻意不含"（`docs/adversarial/08-af-x01-agent-freshness.md`
  同步）。构建时刻只存在于产物之外，不再作为 stamp 字段。
- **Note（测试编写）**：仓库的兼容性注解处理器会把 `List.of(<数组变量>)` 的 varargs 展开改写成"单元素列表"，
  运行期抛 `ClassCastException`；新增测试请用显式循环/`Arrays.asList` 拆分，不要写 `List.of(x.split(...))`。

- **Fixed（重叠监听目录挂载）**：同时监听父目录和嵌套的类输出目录时，挂载根原先取遍历中第一个匹配项。现在选择最具体的匹配根，避免把构建目录误当作类路径根。


## [0.3.0] - 2026-12-10

版本坐标升至 `0.3.0`（`gradle.properties`，模板/示例/README 同步）。详见 [`docs/releases/v0.3.0.md`](docs/releases/v0.3.0.md)：产物身份 build-stamp、读者扫描可证性（风险 42/43）、CI 分层、Mixin 归因修复、对抗载体接入产物门。本轮不建 tag、不发布。
- **Fixed**：读者扫描宣布"没有读者"时，**类文件枚举可能根本没走完**。`RemovedMemberScanner.collectClassFiles` 用
  `Files.walk` 灌读者宇宙，外层 `catch` 与单文件 `readAllBytes` 的 `catch` 都只留一行警告、不参与可证性判据：
  把类根下一个子目录置成不可枚举后，整棵子树被静默丢掉（`post` 只剩批次类），`coverage provable` 仍为 `true`、
  读者为空，于是 `WAIVE_NO_READERS` **放行**——"没看完就宣布没读者"，与风险 42 同源，只是发生在文件系统枚举层。
  改为 `Files.walkFileTree` 并把完整性记进 `ClassFileWalk`：三类失败源各自留读数
  （`kind=subtree-unreadable path=…` / `kind=walk-aborted` / `kind=file-unreadable path=<相对路径>`，类文件数上限同口径），
  `walkComplete` 作为**显式布尔**（不靠"结果集为空"推断——中断的遍历与"枚举完但为空"在结果集上同形），
  可证性判据加第四条理由 `the class file walk over the project roots did not complete (…)` 并排在既有三条之后
  （不掩盖更具体的读数），成立即 `coverageProvable=false` → `NOT_SCANNED` → 走 `LayoutDecisionEngine` 既有的
  "`REMOVED_FIELD`/删过方法 && `!scan.scanned()`"拒绝分支，调用方不新增分支。`[LAYOUT-READERS] coverage` 行新增
  `walkComplete=`/`walkAborted=`/`walkFailures=[…]`，每条失败另发 `warn`。回归
  `tests/src/remold/R43EnumCoverageFailClosedTest.java`（2 用例，只依赖既有 API：不可枚举子树→`NOT_SCANNED`+`REJECT`；
  **可证覆盖 + 无读者仍 `WAIVE_NO_READERS`**）与 `R43EnumCoverageWalkTest.java`（5 用例：三类失败各自带路径可辨、
  `walk-aborted` 不靠结果集推断、五条不可证理由互不掩盖）。行为类在未修复实现上真红
  （`AssertionFailedError`，`expected: <false> but was: <true>`）；记账类需要新 API，故与红基线分开，避免把编译错误当红。真机 `real-jbr.sh` 场景⑤ 由 `WAIVE_NO_READERS` 翻成 `REJECT`
  （`walkComplete=false` + `kind=subtree-unreadable`），其余六行逐列不变；三处变异（删第四条理由 / 吞单文件失败 /
  吞 walk 中断）全部 KILLED。读数与残余面见 `docs/adversarial/22-r43-enum-coverage.md`，状态见 `docs/status.md` 风险 43。
- **Fixed（测试基础设施，取代下面那条"规范文本"收口）**：新鲜度门改判**产物自带的 build-stamp**——`core/build.gradle`
  在 agent jar 与 `core/build/classes/java/main` 里各写一份 `META-INF/remold-build-stamp`（git `sha`/`dirty`、
  `built.at`、`api/src`+`core/src` 全部文件的源码指纹、参与类 `RemoldAgent`/`InitFix` 的 `pre`（构建输出字节）与
  `post`（jar 内 relocation 之后字节）sha256）。`tests/src/AgentFreshness` 的取证对象是**JVM 实际加载的产物**：
  首选 `CodeSource`；本仓库 `AgentBootstrap` 用 bootstrap loader 定义 agent 类（`CodeSource` 为 `null`），此时退到
  `-javaagent:` 运行期参数并要求候选唯一，否则 `INCONCLUSIVE`；stamp **从同一产物里读**。判定分三条轴
  （`product` / `build-output` / `sources`），任一不符即 `STALE` 并点名轴，读不到即 `INCONCLUSIVE`（不算通过）；
  规范文本比对降级为诊断读数（它看不见方法体，因此"stamp 红 + canonical 绿"正是归因证据）。守卫
  `:core:verifyAgentBuildStamp`（挂 `check`，含被篡改 stamp 的负向对照）。载体
  `tests/adversarial/agent-freshness` 扩到 8 行（新增 `stale-stamp`，`stale-stamp`/`source-newer-than-jar`/
  `jar-rebuilt-stale-content` 三行上 canonical 仍 FRESH 而 stamp 判 STALE = 旧门会放行的形态），新增
  `reverse-control.sh`（进程级：本轮 jar→FRESH/0；只改一个方法体的 jar→`STALE(product)`/1 且 canonical FRESH；
  剥掉 stamp 的 jar→`INCONCLUSIVE(stamp-missing)`/2）与 `mutation-check.sh`（删源码轴/删产物轴各杀一行）。
  回扫旧账：INV3 M1（去 `PENDING.clear()`）、M3（`batch.addAll(PENDING)`）在 `mixin-capture --only
  capture-lifecycle`（基线 GREEN）上仍 killed；PR #118 空 `else if` 重插后 `DeadBranchReachabilityTest` 仍
  `2 tests completed, 2 failed`——三条结论均不降级。读数、反向对照与残面（stamp 只覆盖 core；`plugin-*` 无 stamp）
  见 `docs/adversarial/08-af-x01-agent-freshness.md`，状态见 `docs/status.md` 风险 39。
- **Fixed**：`MixinHotSwap.flushPendingTargets` 里同一谓词被写成两条相邻 `else if`，第一条体为空（合并残留），
  使 JVM 级重定义失败（`InternalError`/`VerifyError`）的归因分支**永不可达**——用户看到的是 `isEnhancedHotswapEnabled`
  分支的"去改字段/看 LayoutGate"，而正确提示是"立刻重启，这不是 LayoutGate 拒绝"。删掉空分支（1 行）后归因恢复。
  回归：`tests/src/remold/mixin/DeadBranchReachabilityTest.java`（编译产物谓词计数）与
  `DeadBranchDynamicTest`（真实 `InternalError` + 真实 `flushPendingTargets` 捕获文案），修复前两条均红、修复后绿。
- **Added**：Mixin 线的离线测试底座——`tests/adversarial/mixin-at` 自建 `MixinService` shim（8 个抽象成员 +
  `getPrimaryContainer()` / `IGlobalPropertyService` / `asm-commons` 三个清单外必需项），在普通 JVM 里装起真实的
  `MixinTransformer`，于是 `@At` 能被真实解析而不再依赖手写 ASM 模拟注入。用它可以观测「`@At("RETURN")` 热更成
  `@At("HEAD")`」的终局：trace 由目标类自己写入，v1 `enter;body;exit;handler@RETURN;` → v2
  `handler@HEAD;enter;body;exit;`，每调用恰好一次、旧位置消失。覆盖面与边界（sided 被静默跳过、refmap 未覆盖、
  只验 RETURN/HEAD）见 `docs/status.md` 风险 40。
- **Fixed（测试基础设施）**：探针的"新鲜度"判据此前只比较**探针 classpath 里的** core 类与 `core/build/classes/java/main`
  的产物，而 Gradle 探针任务的 classpath 正是构建目录，真正被 `-javaagent` 执行的那份 jar 从未被取证——于是"jar 陈旧 /
  jar 被人替换 / 加载了别的版本"三种形态下判据照样变绿（实测：陈旧 `-javaagent` jar + 新鲜构建产物 → 退出码 0）。
  现在取证对象改为 **JVM 实际加载的产物**（`RemoldAgent.class` 的 `ProtectionDomain` 定位，jar 走 `ZipFile`、目录走资源流，
  定位不到 → `INCONCLUSIVE` 且不算通过），两侧都抽成**与常量池编号无关的规范文本**（类名/父类/接口、字段与方法的
  `access+name+desc`、排序后的常量）再比哈希，因此对 shadowJar 的 `relocate 'org.objectweb.asm'` 免疫——直接比 raw 字节
  必然假红（同一类构建产物 `8b356510…` vs jar `acf0dca4…`），而"整段字节归一化"也不可行（`RemoldAgent` 还原包名后
  `c6e37daf…` vs `0975cda3…`，shadowJar 还重排常量池）。载体 `tests/adversarial/agent-freshness` 的 7 行覆盖五类失真
  场景 + `INCONCLUSIVE` + raw 对照；`run.sh` 另补"`tests/src` 比 `tests/build/classes` 新就先 `:tests:compileJava`"，
  否则改判据本身会假存活（实测：不重编译时把 relocation 还原删掉，`relocated-jar` 仍 GREEN；修好后同一变异 RED）。
  残余面（已登记 `docs/status.md` 风险 39）：规范文本不含指令流，**纯方法体改动发现不了**（实测插一条 `NOP` 后
  `judge(...)==FRESH`）。读数与两次假存活经过见 `docs/adversarial/08-af-x01-agent-freshness.md`。
- **Fixed**：同一宿主类连续两轮注册补丁且中间没有消费旧补丁时，被替代的 `PendingPatch` 里尚未写入的字段会被
  静默丢弃——它们已经存在于类结构中、不会再出现在后续 Diff 里，也不在 `FieldLedger` 里，于是永久遗忘
  （同族三条终止路径 TTL 清扫 / `afterRedefineFailed` / `discardPending` 都记账，只有替换路径漏）。
  根因是 `InitFix.transformNow` 开头直接 `PENDING.remove(host)`。现在先走 `supersedePending`：`PENDING` 锁内摘除、
  锁外按 `replay()` 过滤后用 `ledgerPutIfAbsent` 建欠账（不覆盖更具体原因、不持 `PENDING` 拿 `LEDGER`）。
  回归：`tests/adversarial/pending-lifecycle` 的 `re-registration` 由声明 red 转绿 + 5 条 `supersede-*`；
  变异（revert 实现）使 `run.sh --strict` 变红。详见 `docs/status.md` 风险 38。

### Fixed

- **风险 42：读者扫描把"没看全"报成"没有读者"**。读者宇宙由 `classToPath` 反推的构建输出根决定，
  根集为空时宇宙里只剩批次类自己，而 `isConclusiveFor` 在这种情况下必然成立，`scanned` 于是永远为 true——
  "扫描未完成就拒绝"的分支从未真正可达，删除成员被判为安全。现在覆盖是否**可证完整**由集合差决定
  （根集非空；带被删成员的批次类有磁盘落点；这些类都在读者宇宙里），不可证时只记录命中的读者、不置
  `scanned`，调用方的既有拒绝分支首次生效。`RemovedMemberScan` 增加三态 `Coverage`，`NOT_SCANNED` 明确
  不得折叠为"无读者"；三个失败理由（未扫描 / 扫描失败 / 范围不可证完整）共用该状态，因为处置相同。
  数量比较（`post.size()` 与批次大小）**不**作为完整性判据：重复、遗漏、额外、同数异集都算不出来。
  回归 `tests/src/remold/R42CoverageFailClosedTest.java`，变异 M-A/M-B 均击杀。

### Added

- **MX-INV-3 变异批**：`session-recovery.sh` 的恢复轮从"发生过一次 redefine"改成"**恰好一次**"，
  被拒轮同时断言"JVM 未被触碰"，探针新增 `pid` 读数使"同一会话"可核。七类针对性变异实测结果：
  flush 不排空 KILLED（`capture-lifecycle` 行）/ 恢复轮重复捕获 KILLED / 陈旧状态永不失效 SURVIVED
  （`LAYOUT-REJECT` 不置 `BLOCKED`，结构性不可达）/ 捕获点重复入队 SURVIVED（队列是 `LinkedHashSet`，
  该处为恒等变异）/ 另三类（拒绝后错误清除、复用陈旧列表、遗漏后续目标）因载体串行轮次**构造不出**，
  如实记为未测。M1/M3 重跑与判据强度结论见 `docs/adversarial/25-mx-inv3-mutations.md`。

### Added

- **MX-INV-3 同会话「拒绝 → 恢复」驱动**：新增 `tests/adversarial/mixin-capture/session-recovery.sh`，
  三组对照（仅合法 / 仅拒绝 / 拒绝后合法）逐行跑在同一进程内，读数带 pid、`MixinService`/`MixinEnvironment`
  identity hash 与 `session.bootCount`，判定全部落在**运行时行为**（宿主返回值与 handler 标记）上，捕获列表
  内部状态不作唯一 Oracle。本次实测：合法组与恢复组通过（恢复后 handler 恰好执行一次），
  **拒绝组判不了**——本环境的生产拒绝路径不可达（布局门接受候选，`redefineDynamic=true`），
  因此整体 exit 3（INCONCLUSIVE），不报通过。行号复核与逐条契约对账见
  `docs/adversarial/24-mx-inv3-session-recovery.md`。

### Added

- **MX-INV-3 载体：同会话捕获列表与恢复能力**：`tests/adversarial/mixin-capture` 在**同一 JVM、同一 Mixin 会话**里
  驱动生产链（真 agent + `MixinHotswapPlugin.onAgentInit` 注册生产重织入桥 + `MixinHotSwap.handleIfMixin` 捕获入口 +
  `redefineDynamic`），Oracle 是宿主自己写的 trace，捕获列表只作辅助证据。实测：同一份字节不再重复 redefine、
  一个真变了的候选恰好一次 redefine、`bootCount=1` 证明没有偷偷新建会话。变异 M1（队列不排空）与 M3（重复追加）
  被击杀；M2（禁用同字节短路）**存活**——去重实际在更底层的字节比较处发生，上层断言不承载因果，已如实记录。
  两条登记：`docs/status.md` 风险 41（裸 JVM 构造不出 Mixin 拒绝面——R2 合成类需平台等价 define、R3 字段路径被
  `[MIXIN-ALIGN]` 墓碑吸收；覆盖面边界，非产品缺陷）与风险 42（`[LAYOUT-READERS] scanned 1 class(es) … dangling=0`
  而载体确有 `invokevirtual` 读者、重定义后当场 `NoSuchMethodError`；已观测、未定位、本批不修）。
  `plan.tsv` 的 `MX-INV-3` 由 `MISSING` 改判 `PARTIAL`。读数见
  [`docs/adversarial/11-mx-inv3-capture-carrier.md`](docs/adversarial/11-mx-inv3-capture-carrier.md)。

- **两台拓扑对抗载体落地（100 类大规模重排 / 同形 N 对 N 歧义）**：`tests/adversarial/anon-bulk` 用真实 javac 在运行期
  生成 100 个结构相同的匿名类，按固定种子重排声明顺序、并按需改子集方法体 / 前插 / 删除，再走真实的
  `AnonClassAligner` + `Instrumentation.redefineClasses`；终局断言是**逐个旧存活实例调用自己的业务方法报回自己身份**
  （8 场景 × 3 种子 = 24 行，错误映射 0）。`tests/adversarial/anon-ambiguity` 造出 3 个全证据面不可区分的候选，
  分析 / 提交 / 实例三层分开判，并配唯一证据对照组防"全拒绝也变绿"。两台载体都已登记进
  [`tests/adversarial/plan-audit/plan.tsv`](tests/adversarial/plan-audit/plan.tsv)（`LA-X02`/`LA-X03` 由 `PARTIAL`
  改判 `EXISTING`），读数见 [`docs/adversarial/04-lax02-anon-bulk-reorder.md`](docs/adversarial/04-lax02-anon-bulk-reorder.md)、
  [`docs/adversarial/05-lax03-anon-ambiguity.md`](docs/adversarial/05-lax03-anon-ambiguity.md)；残余风险登记为
  [`docs/status.md`](docs/status.md) 风险 37。
- **"伪双射会静默对调旧实例实现"从推理变成实测**：`anon-ambiguity` 的 `live/naive-ordinal` 对照把 fail-closed 判决换成
  "按 ordinal 造双射"，三个旧实例的 `kind()` 立刻互相串位（`a1→b2`、`a2→b1`、`kept=0/3`），该行按预期红。这条是
  "歧义必须整族拒绝、不得从物理名/序号猜一个双射"的直接证据，不再是纸面论证。

### Fixed

- **对抗 Oracle 的第一版是自我证明的（方法论教训）**：`anon-bulk` 最初用对齐器自己的 `renameMap` 推导"每个槽位应该跑
  哪个体"，于是任何映射都"符合预期"——它把一次 99 对的交叉错配报成了绿。现在期望值只从**生成源码**推导：旧槽位要么
  跑自己出生时那个体的文本，要么跑自己对应物的新文本，别的一律算错误映射；配套变异 M1（把第一个槽位的类文件换成
  第二个槽位的，JVM 合法）与 M2（跳过 `redefineClasses`）都必须让场景变红，实测均被击杀。

- **`serialization-old-ois` 的 exit 5 归因是错的（缺陷现场与根因）**：concurrency 探针此前把 HAZARD 写成
  "a stale ObjectStreamClass … JDK-level silent corruption"，读起来像 Remold 侧或 JVM 级描述符缓存的问题，且从未与
  不经 Remold 的路径对比过。Phase 0 用 raw（裸 `Instrumentation.redefineClasses`）与 remold（真实两阶段）两路跑同一
  夹具逐条对照：两路**逐字同判**（旧字段 `tag` 读成 `null`、新增 `int` 读到 4 字节压缩引用垃圾值；无 `serialVersionUID`
  时旧流连 UID 校验都跳过），而同 JVM 内新建的流读同一份字节完全干净、热更后 `ObjectStreamClass.lookup` 也已报新字段表。
  真正机制是**流级**描述符 + **槽位搬移**：新增字段落进旧 `tag` 的槽位（偏移 16）并把 `tag` 推到 20，而流仍按自己那份
  已解析描述符的旧偏移写字段。因此归因改为 JDK 序列化层（Remold 无法阻止），探针的 `attribution` 文案与 `HAZARD` 的
  DETAIL 措辞已同步更正（判定值 `HAZARD` 与 `exit 5` 未改）。读数见
  [`docs/serialization/01-ph-x08-phase0-triage.md`](docs/serialization/01-ph-x08-phase0-triage.md)，残余风险登记为
  [`docs/status.md`](docs/status.md) 风险 36。
：新增 job `core-pr-adversarial-gate`——PR 改到
  `core/**`（含 `core/testseam/**`）而对抗探针结果为 skipped / cancelled / failure / 未知，一律判失败；未改 core 直接放行。
  顺带修掉一个死通道：`pull_request.types` 缺 `labeled`，导致「打 `ci:adversarial` 触发对抗探针」从未生效；已补上，并把
  副作用收窄为「labeled 事件只多跑 build-native + adversarial」，不会重跑五腿矩阵、也不会取消正在跑的 run。
- **InitFix 并发写入的两条终局补上了**：新增 `tests/adversarial/initfix-heap`（8/32 线程在 Stage A → 堆扫描 → Stage B →
  Stage C 窗口持续建实例，按四阶段归属校验，已承诺实例零漏修）与 `tests/adversarial/initfix-cas`（走真实条件写路径，
  两竞争者同旧值只允许一个成功、失败者不得覆盖、业务先写不被补丁覆盖）。
- **Stage C 故障注入曾是生产可达的（PR #103 审查阻断项）**：`TwoPhaseCoordinator` 会在默认关闭的缝上再读
  `-Dremold.test.stageCInjectedFailure`，用 TCCL/系统加载器 `Class.forName` 任意类并反射调
  `redefine(ClassDefinition[])`，返回 `true` 即视为"已处理"——于是真实 `Instrumentation.redefineClasses`
  被**跳过**，而 Remold 继续推进缓存与 changeset 台账。任何插件一次 `System.setProperty(...)` 就能武装它；
  `STAGE_C_OPERATION == null` 只证明默认关闭，不证明生产无法启用。现在生产类只剩一个**包可见、默认 `null`、
  发行物内没有任何赋值入口**的槽（`if (op == null || !op.redefine(defs)) inst.redefineClasses(defs)`），武装/属性解析/
  反射加载/轮次计数整体移到 test-only 源码集 `core/testseam/remold/StageCSeam.java`，只进
  `remold-agent-testseam.jar`（`:core:testSeamJar`）；`:core:verifyReleaseAgentHasNoTestSeam`（挂 `check`）
  解开两个 jar 断言发行包无 `remold/StageCSeam*`、无武装字符串、`TwoPhaseCoordinator.class` 无 `getProperty`，
  并断言 testseam jar **确有**该类（避免验收恒真）。回归：`StageCSeamDefaultOffTest` 断言槽包可见且为 null、
  设属性后仍真调 `redefineClasses`。
- **`txcrit` 的 `real-jvm-reject` 是假阳性："真实 JVM 拒绝"从未发生（PR #103 审查阻断项）**：`run.sh` 传的模式串
  是 `real-jvm-reject`，而探测端判的是 `"realreject"`，于是该场景静默落进普通热更 `runSwap()`，脚本又期待
  RECOVERABLE，普通成功即满足——上一版战报"真实 JVM 拒绝 = RECOVERABLE"没有证据支撑。现在：模式名集中在
  探测端常量并通过 `--list-modes` 与脚本逐个比对（不一致直接失败）；未知模式一律 `INCONCLUSIVE`（自检
  `selfcheck-unknown-mode` 要求 exit 2）；`real-jvm-reject` 加不可缺失的硬判据——Stage A 结构生效、Stage B
  补丁生效、**真实 `redefineClasses` 调用计数 ≥ 1**、**JVM 拒绝类型与因果链**、旧体仍可用、台账未推进、
  **另一个类**上的后续合法热更落地且台账只 +1。同时删掉两条恒真断言（`awaitSettled` = `sleep + return true`、
  `group-stuck` 的 `check(..., true, "")`），后者改为"武装期间不得推进 / 解除后必须推进"的真对照；汇总表分
  `stateAtFailure` 与 `finalState` 两轴，历史 POISONED 不再等同于运行时永久不可用。
- **"删方法会被 JVM 拒绝"的假设本身也是错的（同批实测修正）**：JBR 21 + `-XX:+AllowEnhancedClassRedefinition`
  接受方法增删（`changed=1 applied=1`）；父类/接口变更先被 Remold 门禁拒（`HIERARCHY-CHANGED`）；返回类型
  不匹配的方法体也被接受。目前唯一稳定可得且发生在 Stage C 的真实 JVM 拒绝是去掉具体方法的 `Code` 属性
  （内部异常缓冲区 `ClassFormatError: Absent Code attribute ...`，上层抛 `java.lang.InternalError`），夹具据此
  重建；该拒绝触发会话级熔断，恢复证明因此落在另一个类上。

- **Stage C 注入槽位的威胁模型写清了（措辞纠偏，不是行为变更）**：上一条曾把现状说成"生产类只剩一个无人赋值的槽"，
  这句话只在"发行物内没有赋值入口"的意义上成立——槽位本身仍留在生产类里，测试端（`core/testseam` + `tests/src`）
  正是利用同包同加载器给它赋值，任何与 Remold 共享定义类加载器、且能进入 `remold` 运行时包的代码**同样可以**给
  它赋值并跳过真实 `redefineClasses`。准确口径分三层：① 默认 `null`、无属性读取、无 `Class.forName`、无反射加载、
  武装类只进 `remold-agent-testseam.jar`；② `STAGE_C_OPERATION` 包可见但**可被同运行时包代码写入**，发行 jar 里
  没有武装实现只降低"无意启用"的概率，不构成对同加载器代码的防护；③ 威胁模型判定与消解路径（生产构建里把
  Stage C 调用点换成无条件调用、只在测试构建里放槽位）见 `docs/testing/02-stage-c-seam-threat-model.md`。
  禁止把它写成"发行 JAR 完全不存在注入槽位"。
- **读者扫描的"没扫全"曾被读成"没有读者"：补上对抗变异与行为断言（R42 第三批）**：R2 已把
  `RemovedMemberScan` 的三态与 `coverageProvable` 判据落在 `RemovedMemberScanner.applyScanResult` 上，但那条守卫
  没有任何"反向移除后必红"的证据，R1 留下的三个断言缺口也还在。现在：六个针对性变异（空根集被当成可证、带被删成员却无
  磁盘落点、目标类不在宇宙、扫描失败折叠成无读者、用数量比较替代集合差、第三态在决策层被当成安全态）中**五个被击杀**，
  每个都记录了变红用例；第三个（`missingFromUniverse`）**存活并声明为 `SURVIVED-UNREACHABLE`**——读者宇宙由同一批
  key 播种、`Names` 互逆，该判据没有任何可构造输入能触发，属防御分支，本批不删也不改。变异结果必须同时通过 **AF-X01
  build-stamp 门**（jar 内的 `stamp.sources.fingerprint` 与从 `api/src`+`core/src` 重算的值一致）才算击杀，否则判
  `INCONCLUSIVE`；该门在本次跑的其中一轮真实拦下了一次"读到上一轮重建产物"的情形。
  新增断言：同一份"读者在批次外、已编译"夹具在**有读者根**与**空根**下都必须拒绝、但理由不同（前者点名读者，后者是
  `could not complete`）——这把漏报钉在行为上；**可证覆盖 + 无读者仍 `WAIVE_NO_READERS`**（防止把"拒绝一切"当修好）；
  `projectClassRoots` / `isProjectClass` 的首个直测。产品判定分支未改动（`git diff --stat -- core/src api/src` 为空），
  分析与读数见 `docs/adversarial/17-r42-adversarial-and-coverage.md`。
- **`mixin-capture` 载体的新鲜度判据换成产物自带的 build-stamp（mtime 启发式的最后一处主要缺口）**：这台载体原先只比
  `core/src` 与 agent jar 的 mtime，因此"jar 陈旧 / 被替换 / 加载了另一个产物"三种形态都判不出来——正是风险 39 的
  形态在载体层的最后一次复现。现在判定改为**判行 JVM 实际加载的那份产物**：`AgentFreshness` 先按 `CodeSource`
  定位、bootstrap 定义 agent 类时退到唯一的 `-javaagent:` 候选，stamp 条目从同一产物里读，三条轴
  （`product` / `build-output` / `sources`）任一不符即 `STALE`，定位不到 / 缺 stamp / 多候选即 `INCONCLUSIVE`，
  两者都让载体 `INV3B-INCONCLUSIVE` + `exit 3`，**不产出 PASS 或 KILLED**。新增 `gate-control.sh` 三个互不相同的
  反向对照：陈旧指纹 → `STALE(sources)`、剥掉 stamp → `INCONCLUSIVE(stamp-missing)`、**加载副本而好 jar 仍留在
  期望路径** → `STALE(product)`（第三条是唯一能区分"读加载产物"与"读期望路径"的实验）。
  同时更正两处旧记账：①盘点上判"产品可信"的 mtime 载体是**三台**（`mixin-capture`、`pending-lifecycle`、
  `r42-reader-coverage`），不是两台；②MX-INV-3 三个变异旧记的"killed = 退出码 1"在本载体上**不可归因**——
  裸 JVM 下三行本来就是 RED、`--strict` 基线退出码就是 1，红上判红无法区分理由。改用绿行
  (`capture-lifecycle`) 重跑后，M1/M3 仍 killed、M2 仍 survived，但 **M3 的击杀点是 `check.7`「捕获列表未排空」
  而不是旧文档记的 `delta=2`**。另记一条边界：stamp 只描述 `api/src` + `core/src`，`plugin-mixin`
  与 `tests` 的 class 目录不在覆盖面内，所以这三条变异的新鲜度仍由 mtime 哨兵保证，**不可表述为"已被 stamp 验证"**。
  迁移细节与读数见 `docs/adversarial/18-mixin-capture-stamp-gate.md`。
- **对抗测试改为分层执行：PR 只跑 Fast Gate，全量交给独立的每日/手动/标签 workflow**：此前 required 检查
  `Core PR Adversarial Gate (core/** needs a real probe run)` 只消费 `adversarial` 的结果，而后者日常是 skipped，
  于是**改动 core/** 的 PR 必须先由人打 `ci:adversarial` 标签才可能合入**——标签从"请求额外深度检查"变成了
  "合并的前置条件"。现在 `ci.yml` 新增 `fast-probes`（每个 PR 都跑：`:core:verifyAgentBuildStamp` +
  `:tests:initFixOracle` + `:tests:test` + `agent-freshness/run.sh --strict`，`needs: build-native`，不带
  `paths:` 也不带 label 守卫，否则 required 门会拿不到结果），required 门只消费它：`core/**` 改动的 PR 只需
  fast-probes 成功即可合并。完整破坏性覆盖（reject 语料 / soak 100–1000 轮 / GC·并发·序列化 / 真实 JBR 21/25/17
  运行时矩阵）整体搬到 `.github/workflows/adversarial-full.yml`，context 为
  `Adversarial Full (label, not required)`——与 required 明显不同名，**永不进 branch protection**，并自带
  native 构建（跨 workflow 的 needs 不存在），把**被验证的具体 SHA**（dispatch 可用 `sha` 输入指定，给定则
  checkout 的 HEAD 必须等于它）、产物身份（jar 内 build-stamp）、每个探针的 step outcome 与 runner 环境写进
  artifact（`if: always()`）。`ci:adversarial` 标签的语义因此从"解锁 required 门"变成"额外跑一次全量"。
  自检工具 `verify-ci-gate.py` 同步覆盖两个文件，负对照从 11 条扩到 17 条（新增：required 门依赖全量层、
  ci.yml 重新列 `labeled`、ci.yml 残留全量 job、全量层缺 SHA 固定、全量层 context 与 required 同名、
  全量层缺 artifact 上报、全量层丢弃探针），每条都被拒绝；拓扑与迁移前后差异见
  `docs/ci/ci-x01-layered-topology.md`。**两个 workflow 均未在真实 runner 上验证**（本轮读数来自 YAML 解析、
  自检工具与本地 Gradle 命令）。
- **R42 载体改用产物自带的 build-stamp 判新鲜度，mtime 降为诊断**：`tests/adversarial/r42-reader-coverage` 原先用
  "`core/src` 里有文件比 jar 新就拒判"作为前置条件。这条判据两个方向都会错：把"由这些源码构建、之后被复制或
  `touch` 过"的产物判成 `INCONCLUSIVE`（假阴性），又对"别的构建的产物放在期望路径而 mtime 很新"放行（假阳性）——
  后者意味着表格里每一行读的都是没人能命名的字节。现在前置条件问产物自己：`CodeSource` 定位实际加载的 jar
  （唯一 `-javaagent` 候选兜底），从**同一产物**读 `META-INF/remold-build-stamp`，比对 `product` / `build-output`
  / `sources` 三轴；`STALE` 与 `INCONCLUSIVE` 都是 exit 3 拒判，绝不是行结论。判定在 pre-flight 与**每一行的 JVM
  内**各跑一次，所以某行若解析到别的 jar，它连扫描都不会跑。mtime 仍打印在 `diagnostic:` 行里，但**不参与判定**
  （`gate-control.sh` §A 用"stamp 匹配但 mtime 为 2001 年"的产物实测：判定行与新建产物逐字一致，而旧门对同一文件
  会说 STALE）。`gate-control.sh` 另按「stamp 对不对」×「加载产物是不是期望路径那份」交叉四格：①`FRESH/match`
  ②`STALE/sources` ③`STALE/product`（好 jar 仍在期望路径，加载的是被改动的副本——门若信任路径此处必假绿）
  ④`STALE/product,sources`。`AgentFreshness` 在默认包而探针必须在 `remold` 包，故载体加了默认包两行助手
  `StampGate` 与一个按类名的反射跳点，判定逻辑仍是单一实现。mutation 重跑 6 条全部与旧记录一致（MX1/2/4/5/6
  KILLED，MX3 仍 `SURVIVED-UNREACHABLE`），无旧结论需要撤销；产品代码零 diff。读数与边界见
  `docs/adversarial/19-r42-carrier-stamp-gate.md`。
- **风险 42 补上真机 JBR 验证：真 agent + 真 `Instrumentation` 下的六态与成败成对读数**：此前的
  `r42-reader-coverage` 载体用最小 `Instrumentation` 桩驱动扫描，能变"批次到文件的映射"，但答不了"真实 JVM 的
  读者宇宙里三态是否真的出现"。新增 `real-jbr.sh` + `RealJbrProbe`：`-javaagent:remold-agent.jar` 载真 agent
  （`premain` 装真 `Instrumentation`，`getAllLoadedClasses` 真枚举），探针经 `-Xbootclasspath/a:` 与 `remold.*`
  同 loader 以获得同运行时包（扫描入口是包私有），且**每场景独立子进程**（扫描读已加载类，同 JVM 会串宇宙）。
  六态读数：有读者→`REJECT` 并点名 `[r42real.ReaderA]`；无读者→`WAIVE_NO_READERS` 且 `scanned=true`+
  `coverage provable=true`（放行必须有这两项支撑，否则等于"没看就说没读者"）；空根集/无落点/abort 占位→
  `REJECT`，reason 均含 `could not complete`。判别性对照成对给出：同一 `decideLayout` 入口下"无成员删除的热更 →
  `PASS`"与"删成员且有读者 → `REJECT`"同时出现，并各自打印产出它的判决分支，拒绝才可归因到扫描结论。
  **本轮另发现一个未修的产品问题**：把子目录置成不可枚举后，`RemovedMemberScanner.collectClassFiles` 静默跳过该子树
  （单文件读失败被显式吞掉），`post` 只剩批次类、`coverage provable=true`、读者为空，于是 `WAIVE_NO_READERS`
  放行——即风险 42 的形状在文件系统枚举层复现。按批次纪律未改产品代码、未放宽断言，该行记为 `FINDING` 不计通过，
  修复另起批次（把"枚举未完成"计入三轴判定）。读数与边界见 `docs/adversarial/21-r42-real-jbr.md`。
- **MX-INV-3 第二批(b)：把拒绝面构造出来，同会话「拒绝→恢复」首次真正被测**：上一轮 `reject` 候选删掉 `tag()`，而唯一的
  调用点是探针自己——探针类在载体构建目录、**不在宿主类根下**，读者扫描看不到它（`roots=1 post=1`），布局门接受候选，
  于是"拒绝"这一半在本环境不可达。本轮新增夹具 `mxat.app.OutsideReader`（`invokevirtual Target.tag()`），**复制进行目录
  本身并在被拒轮之前加载**，产品随即按自己的判据拒绝：`coverage provable=true walkComplete=true`、`post=2`、
  `dangling=1`、拒绝消息点名 `mxat.app.OutsideReader`、`LAYOUT-REJECT`、被拒轮 redefinitions `1 -> 1`——走的是
  **"有读者"**那条判据而非"不可证"那条。三组对照全部 PASS：仅合法 `trace.legal` 织入生效；仅拒绝 `redefineDynamic=false`
  且 `trace.afterReject` 与上一版逐字相同；拒绝后合法 `recovery.redefineDynamic=true`、`trace.recovered=v3`、`handler@`
  恰好 1 次。行为 Oracle 三条均成立（被拒变更未生效、后续变更生效、无重复执行），捕获列表内部状态未作 Oracle。
  C1/C3/C4/C5 证实，C2/C6/C7/C8 仍未测并写明缺什么。会话读数需说明一处：Mixin 的服务 identity 在**第一次捕获**时才解析
  （`getService()` 此时才建），故"同会话"的基线取在捕获之后、被拒轮之前，被拒轮与恢复轮的服务对象相同
  （`5ffead27 -> 5ffead27`）、`bootCount=1`。产品代码零 diff；读数与边界见
  `docs/adversarial/24-mx-inv3-session-recovery.md` §7。
### Known issues

- **Stage C 失败后打的 "RESTART is required" 在本轮已恢复的情况下仍然出现（日志误导，未修）**
  - 现象：两阶段热更的 Stage C（提交新方法体）失败时，事务摘要行写
    `N class(es) stayed at stage A (old behavior) — RESTART is required for those.`
  - 条件：Stage C 的 `redefineClasses` 抛错（实测用注入缝与真实 JVM 拒绝两种故障源复现）；被 requeue 的类在同一
    shake 窗口内随后由**单阶段**重试成功，类已推进到新方法体。
  - 根因：摘要行在 Stage C 失败当刻就发出，而"重试是否在同窗口内成功"发生在它之后；该行不区分
    "停在 Stage A 且无人接管"与"停在 Stage A 但已排队重试"，于是把已自愈的情况也写成需要重启。
  - 影响：运维/用户按提示重启客户端，而实际上热更已经完成——多余重启会丢掉本可保留的运行期状态。
  - 状态：**未修**（本批次边界是"先只加观测，不动生产语义与文案"），修复方案待定。生成方案建议见
    [`tests/adversarial/txcrit/README.md`](tests/adversarial/txcrit/README.md) 的"最小修复方案建议"；
    两种故障源下的实测读数见同目录 `run.sh`。

### Fixed

- **语料校准是显式契约，不再靠"CI 的 JDK 恰好没变"**：T10 拒绝语料的字节是 javac 的函数、判定基准绑定 JDK 21，
  这两件事现在记录在 `corpus/calibration.json`；javac 或判定运行时**主版本**不符时 `run.sh` 在编译夹具之前就失败，
  并打印两侧版本与两条出路（人工重新校准，或显式 `--allow-runtime-drift`——后者会在汇总行打 `DRIFT ACCEPTED`，
  标明这次是测量不是判定）。这样升级 CI 的 JDK 时会响亮失败，而不是悄悄换掉判定基准。
- **`gc-storm` 在慢机器上的假 CRASH**：看门狗从硬编 180s 改为按预算派生（`GC_STORM_BUDGET_MS/1000 + GC_STORM_HEADROOM_S`，
  默认 60s + 240s = 300s），单轮不可中断的部分有了余量；显式 `RUN_TIMEOUT` 仍压过一切，超时仍如实判 `CRASH`。
- **门禁检查现在常驻每次 PR**：T10 拒绝语料的纯 JVM 组（0xCB 非法操作码 / StackMapTable 结构 / major<50 +
  负向对照）已挂进 `:tests:check`（`rejectCorpusJvm`，默认 4 条代表形态≈9s，`-PrejectCorpusFull=true` 跑全部
  45 条≈33s）；增强 JBR 崩机回归组（G）与长稳压测仍在 nightly / `ci:adversarial` label。缺 JDK 21 toolchain、
  非 Linux 或 agent jar 未建时打印 `SKIPPED: <原因>` 并继续，不静默变绿。顺带修掉 reject 载体的写死路径
  （`/home/ubuntu/.jdks/temurin-21.0.13`），这正是手动触发 nightly 时 GitHub runner 上失败的原因。
- **`twoPhaseProbe` 的 tier-4 前置抖动（CI 唯一噪声源）**：不再"睡等固定时长 + 超时后 WARN 继续"，改为有界
  就绪探测——每批短调用后读 `-Xlog:jit+compilation` 增量，确认 `jit.C::loop` 出现 level-4 行且时间戳落在本
  样本启动之后才 `redefineClasses`；未就绪则重建样本重试一次，仍不就绪显式 FAIL 并打印缺口。修掉三个真实
  根因：超时降级成警告、轮询读整份日志把自身编译顶上去把被测方法饿死、日志纳秒与 `System.nanoTime()` 时钟域
  混用。读数：正常档 72/72、5 连跑稳定；`-XX:TieredStopAtLevel=1` 档三条前置各走满重试后显式 FAIL。
- **老于 Java 6 的 class file 能穿过入口门禁，在 JBR 25 增强重定义里直接崩进程**：门禁的 major 判据只看
  区间 `45 <= major <= MAX`，只回答"JVM 能不能解析"，不回答"增强重定义能不能安全排序"。实测把一份合法类的
  `major` 改写成 `45`（Java 1.1，无 `StackMapTable`）后送进 `redefineClasses`：JBR 25.0.4.1 在
  `VM_EnhancedRedefineClasses::do_topological_class_sorting` SIGSEGV（exit 134），JBR 21 抛 `InternalError`，
  标准 JDK 抛 `ClassFormatError`——没有异常可捕获、没有回滚可做，只能在进 JVM 之前挡。修法：新增
  `majorSafetyProblem()`，① 拒绝 `major < 50`（Java 6 起 `StackMapTable` 才成为必填）；② 若该类活跃字节
  还在 `bytecodeCache` 里，payload 的 `major` 与之不一致也拒（热更永远不该改变 class 版本，降级是畸形、
  升级需要重启）。回归：T10 corpus 新增 `B08-legacy-class-major`，`reject/run.sh --strict` 45 条目
  REJECT 36 / FAIL 0 / CRASH 0；单测覆盖"过老拒绝 / 与运行版本不一致拒绝 / 同版本放行"三例，变异
  （回退该判据）转红 1/1。
- **非法操作码能穿过入口门禁，在增强重定义下直接把进程打死**：门禁的"ASM 全结构解析"用空 `ClassVisitor`
  调 `ClassReader.accept(...)`，visitor 不返回 `MethodVisitor` 时 ASM **直接跳过 `Code` 属性**——于是方法体指令流
  从未被检查。corpus 条目 `B01-illegal-opcode`（`value()` 首字节改成保留操作码 `0xCB`）就这样走到
  `redefineClasses`：标准 JVM 由验证器拒绝（`VerifyError`），JBR 21/25 + `AllowEnhancedClassRedefinition`
  却**真正应用**它，随后调用该方法瞬间 SIGSEGV（hs_err Java 栈顶 `Victim.value()I+0`，退出码 134）。
  修法是新增 `BytecodeCodeCheck`，在 ASM 结构检查之后按 JVMS 6.5 校验每条 `Code`：保留操作码
  `0xCA`–`0xFF`、`tableswitch`/`lookupswitch` 的 padding 与目标表、`wide` 形态、分支目标、局部变量索引上界、
  异常表区间（栈映射仍交给 JVM 验证器，避免自研验证器误拒合法类）。回归：`B01`/`B02`/`B05`/`B06` 由
  "JVM 拒绝"改为"门禁拒绝"，`tests/adversarial/reject/run.sh --strict` 全绿（44 条目 REJECT 35 / FAIL 0），
  而**故意绕过门禁的对照仍崩**——证明是门禁在挡。单测 `BytecodeCodeCheckTest`，变异（关掉保留操作码判定）
  转红 1/1。
- **阶段 B 补丁失败只留一行 error，"新代码 + 旧数据"的半完成状态不可观测**：阶段 A 已换布局、阶段 C 仍提交新
  方法体，因此补丁失败后存活实例跑着**新方法体、被补字段停在类型默认值**。此前只有 per-class `error` 一行，
  长日志里会消失，且与 `[HOTSWAP-SKIPPED]`（"本轮没生效"）语义相反。现在 `handleStageBFailure` 把类收进本批
  失败集合，`stageBFailureSummary` 打 `[HOTSWAP-PARTIAL]` 点名每个半生效类（说明方法体**已**生效、字段值**未**
  生效、需重启），两阶段摘要行带 `stageBFailed=N`，动态单类路径同样以"非干净成功"返回。回归
  `StageBFailureObservabilityTest`（记录/文案/空集负对照），变异（去掉记录）转红 1/1。
- **允许类型变更时公告的语义与实测相反（日志掩盖可赋值旧值的保留）**：8263b13 默认放行实例字段类型变更后，
  `[LAYOUT-REINIT]` 写的是 "existing instances will be reset from the new constructor initializer"，但真机读数
  （裸重定义 `FieldTypeMatrixProbe`，生产流水线 `TypeChangedFieldResetProbe`，JBR 21/25.0.2）是「旧值实际类对新类型
  仍可赋值则保留，`null`/不可赋值才归零并由 InitFix 写新初值」。三处公告（`AnnotationTransformer`、
  `BatchLayoutCoordinator`、`DynamicRedefineExecutor`，后者还写着已废弃的 "authorized by @RemoldReinit"）统一改走
  `LayoutReinitLog.allowance(...)`，文案按实测语义重写；`TypeChangedFieldResetProbe` 的 R1 期望同步更新
  （默认模式已放行，断言可赋值旧值保留 + 公告含可赋值规则），并新增 `LayoutReinitLogTest` 钉住文案与三个调用点。
- **新增字段初值引用了"本批新编译/重编号的匿名类"时整类被拒**：可见性判定只能查批次视图 / 运行期字节 / 源码基线，
  而本批刚注入的类三处皆空 → 构造器 `protected` 判 `unknown` → `[INITFIX-REFUSE]` 把宿主踢出批次
  （现场：`new field val movedOp = object : IntUnaryOperator { ... }`）。修法是在**注入点**把字节登记进批次旁路表
  （`InitFix.registerBatchClassBytes`），并保证清空点在对齐/注入之前。
- **宿主被踢出批次后未联动回滚**：`LAYOUT-WAIVE` 与子匿名类仍按"宿主在批次内"生效，旧宿主代码调用已删成员当场
  `NoSuchMethodError`（`MovedOuterTarget$Inner.getMovedOp()`、`CounterAnonTarget$1.<init>(CounterAnonTarget)`）。
  修法是踢出时级联匿名类族、同时摘掉 `definitions`，并在 redefine 前按跳过裁决做最后一致性剪枝。

- **回退"类型改变字段无条件写"（#73 的回归）**：`FieldTypeMatrixProbe` 在 JBR 21 与 25.0.2 上的一致读数表明，DCEVM
  迁移引用类型字段时**按旧值对象的实际类判定**——可赋值（`String`→`String`、`Integer`→`Number`、`ArrayList`→`List`、
  `Object` 窄化到 `String`）保留原对象；不可赋值（`Integer`→`String`、`AtomicInteger`→`Integer`）或旧值为 `null` 时槽位
  直接是 `null`；基本类型/装箱变更一律归零值。因此 #73 之前的"仅当槽位仍是类型默认值才写"守卫本来就是正确的，
  #73 的无条件写既无必要（不可赋值时槽位已是默认值）又有害（可赋值时覆盖了合法状态，`ArrayList[kept-state]` → 空表）。
  现已回退该无条件写与合成的清零切片，保留 `[TYPE-CHANGED-FIELD]` **只检测不写**的三态告警。
  变异：恢复无条件写 → 存量状态丢失断言转红；取消类型改变检测 → 告警断言转红。

- **类型改变的字段会留下"旧类型的对象"**：DCEVM 把描述符变更当作"删旧+加新"，但**存量实例槽位里的旧值会被迁移保留**
  （探针实测：真机 JBR 21 读回来仍是原对象）。此前该字段虽进入"新增字段"候选，但补丁走"仅当仍是类型默认值才写"的
  条件写，那个非默认的旧值让写入**静默跳过** —— 字段就以新类型的身份带着旧类型对象留在堆里：类型可赋值时静默作用在
  错对象上，不可赋值时才在下次 cast 处炸。现在类型改变字段一律**无条件写**：能提取到初值就写新初值，提取不到
  （如 `this$0` 由构造器参数赋值）就写新类型零值并告警（`[TYPE-CHANGED-FIELD]`）。
  说明：默认 `layout_gate=reject` 时这类改动本来就被整轮拒绝（`[LAYOUT-REJECT]`），本条覆盖的是 `warn` 强制放行路径。

- **匿名类宿主本身是匿名类时，旧侧永远是 0（现场：Kotlin 属性里嵌套的匿名对象）**：旧侧分桶用"名字剥尾部
  数字 + 待对齐集合过滤"解析宿主。kotlinc 把属性名拼进类名（`Host$3$innerObj$1`），剥数字得到的是
  从不存在的 `Host$3$innerObj`，于是该旧类进不了任何桶（`level 2: old=0, new=1`）。后果：每次编辑——哪怕
  只改方法体——都被当成新类重新编号（`$innerObj$2/$innerObj$3`），存量实例永久停在旧代码，而且**绕过布局门**
  （没有配对就没有布局检查）。现在宿主按字节码属性解析（属性须与名字自洽，过期时沿名字父链找到第一个真实存在的
  祖先），并且不再用"待对齐集合"作为入桶过滤条件。
- **字节重写漏掉宿主链改名，导致运行期类名与属性不自洽**：重写只用了组内 renameMap，`EnclosingMethod` 里
  的宿主名字仍是编译期名字（现场：注入出来的 `$3$innerObj$2` 自报 `EnclosingMethod=$4`）。下一轮旧侧按属性
  解析就找不到宿主，又退回"重新编号"。重写时并入宿主链改名（`$4`→`$3`），顺带避免
  `Class.getEnclosingClass()` 指到错误的类。

### Added

- **探针证据口径前置断言**：新增 `tests/src/AgentFreshness.java` 作为唯一入口，探针启动时比对"实际加载的 agent 类"与
  `core/build/classes/java/main` 产物的 SHA-256，并打印 `sha/branch/tree`。此前的代价是真实的：变异不转红曾被误判成
  "断言不承载因果"，实际是工作区切了分支、探针跑的是上一版代码。
- **CI 的 P0.5 探针矩阵加入 JBR 25 腿**（`17`/`21`/`25`）：现场运行期是 JBR 25.0.2，而此前只在 17/21 上验证。

- **跨宿主复用的 JVM 层可行性探针**（`tests/src/DcevmCrossHostProbe.java`，真机 JBR 21.0.8）：把「字段描述符能否原地改」「嵌套类能否改属 `NestHost`」这两条一直靠推理的假设变成读数。结论：两条都成立——描述符 `LA;`→`LB;` 被当作
  "删旧字段+加新字段"接受，`NestHost`/`NestMembers` 可在同一轮改属且改后旧类名能访问新宿主私有成员。附带发现：
  存量实例里的旧值**不会被清空**（读到的是原对象），所以限制复用的不是"值缺失"而是"值类型错位"。

- **外层匿名类顺移后，内层嵌套匿名类被整类移出本批（现场：Kotlin 属性里的匿名对象）**：外层被匹配回旧槽位
  （`Host$4`→`Host$3`）后，内层 `Host$4$innerObj$1` 的分组名虽已改写为 `Host$3$innerObj$1`，但**字节里**的
  `EnclosingMethod` 仍写着编译期的 `Host$4`，准入判据拿它比对宿主 `Host$3` 判否 → 宿主层级桶为空
  （`level 1: old=0, new=0`）→ 子类被 `ANON-NOT-ALIGNED` 移出本批，存量与新建实例都停在旧版本。
  对齐器现在接受"能映射到本宿主的改名前的 EnclosingMethod 名字"（别名集合按宿主组设定、对齐结束即清空），
  配对与改名都由对齐器自己完成，不再依赖"分组时先把名字改对"这一时序前提。
- **捕获桥日志把重排报成缩减**：成因判据从"映射方案长度"改为"捕获表本身"（缩减 / 合成增长 / 重排 /
  换类型四档），现场 2→2 的重排不再打印 `capture list shrank`。

### Added

- **lazy_load 下重编号匿名类必抛 `NoClassDefFoundError`**（崩溃级，现场：Mindustry + ModTools/Arc 把模式切成
  `lazy_load`）：对齐器重编号/新合成的匿名类，其**运行期名字**在磁盘上根本不存在（磁盘只有编译期名字，如
  `Host$3` 而宿主引用 `Host$5`），按名懒加载永远找不到 → 下一次 `new Host()` 直接崩。改为对这类类主动
  `defineClass`，并以**宿主类的加载器**作提示：按路径推断会退回按包名猜，把类装进宿主看不见的加载器
  （定义"成功"、构造照样抛）。同一条链上还有更早的一处：指纹"磁盘未变即跳过"按**原始磁盘名**判定，
  于是运行期名与磁盘名不同的类被当成"没变"整批跳过、从未定义——这也是既有 class-mode 探针 prepend 场景
  在重编号可见后变成 NCDFE 的原因。
- **外层匿名类顺移后内层嵌套匿名类断链 → Stage A 整族回滚**：外层被匹配回旧槽位（`$4`→`$3`），而它的
  内层编译成 `$4$innerObj$1`、旧侧对应 `$3$innerObj$1`；内层作为独立宿主组仍用改名前的宿主名查找
  （`level 2: old=0`），随后 Stage A 判定"宿主与其匿名类未一致重定义"回滚，存量内层实例永远停在旧版本。
  现在把外层改名传播到尚未处理的内层宿主组（桶键、类名、字节、源路径、指纹名一并迁移），并在对齐结果
  入批后重写祖先类自身字节；真实宿主先于其匿名子类处理，匿名宿主之间的相对顺序保持不变（重排会改变
  新槽位分配）。
- **宿主引用了一个没人定义的类**：改名目标既没有可装字节、也不是已存在的类时，整族 fail-closed 拒绝，
  不再留下"宿主已改名指向幽灵类"的半生效状态。
- **捕获桥运行期日志不再一律宣称"缩减"**：缩减 / 重排 / 合成增长在构建期定种类并存进 location，
  日志按实际成因打印。

### Added

- **文档与实现不一致：接口变更的处置**（无代码改动，口径修正）：`docs/topology/08-decisions.md` D-ANON-7 与
  `docs/status.md` 曾表述为"父类**或接口**变动一律熔断"，而 `ClassDiffUtil.mustRejectHierarchyChange` 对接口
  增删只在**没有**增强重定义时拒绝。JBR 21 实测（`:tests:hierarchyChangeProbe`，17 条断言）：活类新增接口后
  **存量实例**的 `instanceof` 立即为 `true`、经新接口调用返回新实现，删除后回到 `false`，原接口不受影响；
  父类变更仍按名拒绝（`HIERARCHY-CHANGED`）且类继续以旧父类可用。口径统一为"父类变更不支持；接口增删在
  JBR/DCEVM 下支持，标准 HotSpot 拒绝"。

### Added

- **Kotlin 匿名类被当成"宿主不存在"的整族（P0，`reload`）**：宿主是从类名剥尾部 `$<数字>` 得到的。JVM 规范
  里的匿名类确实叫 `Host$1`，但 kotlinc 把属性名/方法名/局部变量名拼进类名：`KtAnonTarget$propAnonA$1`、
  `KtAnonTarget$makeUnnamedAnons$1..$3`、`KtAnonTarget$makeLocalNamedAnons$first$1`、
  `KtAnonTarget$outerAnon$1$innerObj$1`。剥完得到的是**从不存在的宿主**（`KtAnonTarget$propAnonA`），
  于是这一族在宿主解析阶段被整批移出，或按假宿主分组后编号冲突。实测 kotlinc 2.3.0 产物：每个匿名类都带
  `EnclosingMethod` 指向真实外层类，而 `InnerClasses` 的 `outer_name_index` 是 0（取不到宿主）——宿主只能
  从 `EnclosingMethod` 取。新增 `AnonHostResolver` 统一解析宿主/后缀路径/序号，分组、拒绝通道、Stage A
  目标校验共用同一份判据。真机读数：三轮序列的违规从 8 条降到 0。
- **对齐器对 Kotlin 具名匿名类"看不到任何类"**：`normalizeMap` 用 `Host$数字` 名字判据过滤输入，kotlinc
  形态被整批过滤掉，对齐器看到 0 个类、产出空 rename map 却对外表现为"处理过了"。改为属性优先判据。
- **局部变量改名后存量实例永远停在旧版本**：改名让类名从 `$m$first$1` 变成 `$m$renamedFirst$1`，名字父级
  是从不存在的 `$m$first`，两侧被分到不同作用域（实测 `level 1: old=0 new=0`，改名类落到 level 3 的假父级），
  逐层推进永远配不上。新增跨作用域"同声明点"补配（外层方法 + 描述符 + 序号唯一、拓扑签名一致、布局兼容），
  并对"源码父级不存在"的映射放行前缀不变量。真机读数：改名后存量实例到达 v4。
- **序号的来源**：`parseIndex` 对 kotlinc 形态恒返回 -1，任何按声明序号排序的层都是瞎的；改为从解析器取。

### Added

- **`@JvmStatic @OnReload` 双触发**：`companion object` 里的 `@JvmStatic @OnReload fun ping()` 在字节码上出现两次
  ——外层类的静态转发器 + 它委派的 `Companion` 实例方法。派发按类遍历已标注方法，于是同一次热更里回调体执行
  两遍（探针实测 `actual=2`）；重建缓存、翻转标志一类的回调会把工作做两遍。派发现在按**实现**去重
  （`内部名#name#desc`，批次级集合）：静态成员若方法体是"取伴生对象 → 调同名同描述符"的纯转发器，则记下
  **被调方**的实现键，目标类自己派发时发现键已被占而跳过；实例派发走同一集合，顺序无关；调用抛异常会释放
  键（"没跑成"不算"跑过了"）。转发器判据刻意收窄：只有一条 INVOKE、同名同描述符、无字段写、无跳转。
  证据：`:tests:onReloadJvmStaticProbe`（JBR，8 断言）—— R0 必须恰好 1 次（关掉去重实测 2 次），R1 对照
  保留"真静态体 + 无关实例回调"各一次；revert 变异击杀。
- **kotlinc 形态的捕获桥端到端实证**（上一版只到谓词单测）：`impl (III)I` + `samMethodType (Object)Object` +
  `instantiatedMethodType (Integer)Integer` 的夹具在真实重定义里能建出桥，旧 lambda 经桥进入 v2 实现
  （`8 → 11`，且断言了 `BRIDGE` 事件，排除"孤儿体保留恰好看起来正确"）。红色基线（关掉装箱等价）下旧 lambda
  停在旧体（`8`）、不建桥、2 条断言红。夹具特意用 `(int, String)` 两种不同类型的捕获：同类捕获会让子序列映射
  歧义、桥被正确拒绝，那样探针会为错误的原因变绿。

### Added

- **Kotlin `PASS_A` 锚点被无锚点候选抢走**：构造器里新插入一个没有 PUT 消费端的 lambda、而旧组里另有
  被唯一 PUT 字段锚点指名的 lambda 时，单趟遍历会先让无锚点候选落到"同名 → 第一个合法候选"的兜底，
  把锚点槽位吃掉；随后锚点候选只能另找旧槽，存量实例上的旧 CallSite 于是静默执行新语义（`111 → 1004`）。
  `step2PassA` 拆成两段：先跑完全部能在旧组命中**唯一** PUT 锚点的候选（`step2PassAAnchored`），再让其余
  候选走原有回退（`step2PassAFallback`，条件与择优顺序逐字保留）。准入与落账抽成 `legalPassAOld` /
  `pairPassA` 共用，`hasUnmatchedChild`、`upDepth<0`、深度/shape/签名/callee 证据门与 `passAPairs` 计数不变。
  证据：`LambdaAlignerPassAOrderTest`（两种声明顺序 + 确定性 + 无锚点回退对照），变异移除两段式即红。
  实测补充：javac 夹具里 PASS_A 按**槽号倒序**遍历，所以"无锚点声明在前"反而侥幸正确，真正复现缺陷的是
  "锚点候选在前、无锚点候选在后"；两种顺序现都被锁死。
- **Kotlin 原始类型 lambda 的捕获桥全灭**：`(Int) -> Int` / `() -> Int` 的 impl 描述符是原始的 `(I)I`，
  而 indy 的 `instantiatedMethodType` 是装箱的 `(Ljava/lang/Integer;)Ljava/lang/Integer;`；javac 从不产生
  这种分离，于是"捕获表 ++ 实例化 SAM 形参 == impl 描述符"这条布局自检对该族**两侧同时**不成立，桥全部
  退回幽灵桩（`CAPTURE-BRIDGE-SKIPPED … matchCount=0`）。`layoutHolds` 现接受逐位"相等或 primitive↔包装类"
  的等价，其余（位数、原始↔原始、引用↔引用）一律照旧严格；放宽只发生在布局证明里 —— `bridgeGatesHold`
  另加一条**转发边界严格**校验（同元数、同返回、同尾参类型），避免把 `Integer` 压进 `int` 形参（那是
  VerifyError 而非"少建一座桥"）。证据：`LambdaCaptureBridgeBoxingLayoutTest` 8 例 + 两处 logic 变异击杀。
- **`INIT-DRIFT` 把别人的容器当成继承字段**：Kotlin 捕获的 `var` 编译成 `kotlin.jvm.internal.Ref$IntRef`，
  宿主 `<init>` 里会有写 `Ref$IntRef.element` 的指令；该字段既非本类声明也非继承，旧判据"非本类声明即继承"
  却打出 `inherited field initializer changed but will NOT be replayed: element`，把用户引向无关的父类。
  切片扫描现在记录每条 `PUTFIELD` 的 owner，并解析宿主的可证祖先链（批次字节 → 运行期字节）；只有写入者是
  祖先时才按 `inherited` 报，证明不了一律静默（这是告警面，宁可漏报不可错报）。可证的 double-brace / 子类
  写父类字段与父类 `@RemoldReinit` 两段文案保持原样。证据：`InitializerDriftOwnerTest` 4 例 + logic 变异击杀。

### Added

- **Kotlin 宿主/匿名两阶段锁死**：宿主类累计 ghost + bridge 之后，`compileKotlin` 每轮都会重新输出宿主
  `.class`（内存字节与磁盘不同 ⇒ 进 Stage A），而匿名类 `.class` 磁盘字节未变、被过滤成 Unchanged，
  于是既不在 `requested` 也不在 `ok`。旧判据要求"每个已加载 target 都必须在 ok 里"，每轮都判
  宿主/匿名不一致并打 `ROLLED-BACK-A`，整个宿主锁死到重启。
  `stageAConsistent` 现对 target 侧套用与宿主侧**对称**的 requested 豁免；"提交了却没成功"的 target
  依旧回滚。`StageARequestedScopeTest` 的旧期望按新契约翻转（失败形态写进注释），变异去掉豁免即变红。
- **新增字段初值不可提取时不再"只补一半"**：`InitFixSliceExtractor` 的白名单拒掉真实存在的初值表达式
  （Kotlin `?:` / `if` / `when` 的分支指令、以及部分非直线形态）时，旧行为是"重定义照常生效、补丁没有"，
  存量实例上该字段停在类型零值 —— 对 Kotlin 的非空 `val` 就是"声明非空却读到 null"，NPE 出现在离热更
  很远的位置。现在由批次门整类拒绝：日志 `[INITFIX-REFUSE] <class>: new field initializer cannot be
  extracted (<field> -> <reason>) … RESTART to adopt this class`，跳过台账记
  `INITFIX-UNEXPRESSIBLE-INIT`，对齐事务回滚、暂存补丁丢弃（新增
  `InitFix.discardPending`：**不**把它记成 "redefine failed" 债务），本批因此 0 生效时也不会打成功行。
  - 判据只认 `InitFix.UNEXPRESSIBLE_INIT_PREFIX` 这一族（"源码写了初值但提取不到"）；初值来自构造器
    参数、或压根没写初值的字段保持原行为（默认零值本就是源码语义），不受影响。
  - 单测 `InitFixUnexpressibleInitTest` 5 例（提取不到/其它拒绝/非新增字段/静态新增/已接受）；
    探针 `:tests:initFixUnexpressibleProbe`（JBR 真机，26 断言）：R0 基线生效 → R1 拒绝且存量实例留在
    旧版本、类定义未更新、无成功行 → R2 对照（常量初值 + 无初值字段）照常生效，证明不是一刀切拒绝。
    变异：门恒空 → 探针 R1 全红 + 单测红；把"所有拒绝都算不可提取" → `otherRejectionsAreNotTreatedAsUnexpressible` 红。

### Added

- **摘要假成功与计数虚高**：`HotSwap successful: N classes redefined` 之前用的是"本批提交给
  `redefineClasses` 的定义个数"，其中混着仅因磁盘文件被重写而被重新读取、字节与运行期完全一致的类。
  真机读数（`tests/anon-field-shape-drill/evidence/retype-reject.txt`）：用户改的匿名类被后置布局校验
  `ANON_ALIGN_VALIDATION` 拒绝、终局 `ver=1` 根本没生效，日志却同时打
  `HotSwap successful: 2 classes redefined` 与 `2 class(es) were skipped … did NOT take effect`
  —— 那 2 个"成功"是同批里未被改动的对照类（`[POST] post-processing 2 class(es): [drillprobe.DrillCtl,
  drillprobe.DrillCtl$1]`）。排查时这一行先入为主，自动化探针按关键字判胜也会假绿。
  - 计数口径拆成四个独立数：`changed`（上一轮源码字节 ≠ 本轮磁盘字节，读文件阶段判定、按类去重，
    含被门拒绝者）/ `applied`（其中进入 `redefineClasses` 并成功者）/ `noop`（提交了但字节未变）/
    `skipped`（跳过台账），见 `core/src/remold/RedefineSummary.java`；批量性能行同步改为
    `changed=…, applied=…, noop=…, skipped=…`，不再有"按阶段累加"的可能（同一类在阶段 A/C 各提交
    一次也只算一个）。
  - **红线**：`applied == 0` 时禁止打印成功行，改走 `[HOTSWAP-SUMMARY] 0 changed class(es) took effect
    this round — nothing reached the JVM.`（`warn` 级）并点名跳过名单。
  - 两处零生效路径（`definitions` 为空 / 非空但全是 no-op）统一走同一出口 `emitSummary`/`emitNoEffect`，
    措辞与计数不再分叉：Kotlin 宿主名后缀族整族被拒的三种形态实测都只打一条
    `[HOTSWAP-SUMMARY] 0 changed class(es) took effect this round`，且四种场景全程 0 次 `HotSwap successful`
    （`tests/src/KotlinClassModeProbe.java`，`KCM-TOTAL scenarios=4 failed=0 violations=0`）。
  - 单测 `RedefineSummaryTest` 7 例锁死两条性质（零生效禁称成功、两阶段同类只计一次）；变异 2/2 击杀
    （`nothingTookEffect()` 改恒假 → `zeroEffectiveMustNotClaimSuccess` 红；去掉按名去重 → 
    `twoPhaseSameClassIsCountedOnce` 红）。真机复验：改类型格现为
    `[HOTSWAP-SUMMARY] 0 changed class(es) took effect … 2 unchanged class(es) were redefined as no-ops.`
    （`changed=1, applied=0, noop=2, skipped=2`），新增格为
    `HotSwap successful: 1 class(es) redefined. 3 unchanged class(es) were redefined as no-ops.`。

### Added

- **UI 元素源码视图（`UiSource`，调试只读）**：`plugin-arc` 新增 `remold.uihook.UiSource` /
  `SourceSnippet`，把 `CellPropertyRef` 记录的创建站点（host 类/方法/行号）解析成源码片段：
  `UiSource.of(cell)` 默认返回目标行前后各 4 行上下文（`of(cell, context)` 可调），
  `UiSource.of(element)` 按元素反查受追踪 Cell。片段带行号与 `>` 目标行标记；源码根取
  `-Dremold.source_roots`（别名 `-Dremold.agent.source_roots`，按主机路径分隔符切分），未设置时
  探测进程工作目录的 `src/main/java` 与 `src/main/kotlin`；解析不到时输出位置 + 原因，不抛异常。
  前提是 `CellPropertyRef` 追踪已开启（模组侧 `CellPropertyRef.enable()`）；未开启或元素未经
  Table/Cell 创建链绑定时返回带原因的片段。
  `CellPropertyRef` 侧新增只读访问器 `identityOf` / `sourceFileOf` / `helperSourceFileOf` / `cellOf`，
  创建站点记录新增栈帧 `SourceFile` 名。下游模组以 compileOnly 依赖 `plugin-arc` 调用。
  `UiSourceViewTest` 9 用例（上下文窗口、首尾夹取、目标行标记、源码根解析、类名回退、站点反查、
  未追踪 Cell 提示）。
- **加载前沿与出生水位线（load frontier / birth watermark）**：把"代码何时被改"与"类何时被懒加载"分开记账，
  规格见 `docs/vcs/07-load-frontier-and-birth-watermark.md`。
  - `LoadFrontier`：单调水位线 + 有界出生队列（标量三元组），队列触限或哈希不可解析即进入
    `conservativeOnly()`，结论一律推向保守；`droppedBirths` / `unresolvedBirths` 进本轮 manifest。
  - 出生信息随 Manifest 与回放包落地：`BytecodePack.FORMAT_VERSION=2`，旧包 `REFUSED_LEGACY_PACK`、
    畸形 `REFUSED_MALFORMED`、更高版本 `REFUSED_FUTURE_PACK`；`algoVersion` 数值 ≥ 3 才参与前置像。
  - `PendingLoadPatch`：出生点补丁只在"未织入、非 Mixin 目标、能解析到工程 Raw"时生效，
    每次判决都消费待决项，点分/斜杠双向归一。
  - `MixinTargetIndex` 三态 + 发布时序：启动窗口 `available=false`，`isHostReady()` 懒发布；
    2000 次发布并发回归覆盖 clear-then-fill 竞态。Fabric 1.21.1 实测读数见
    `tests/fabric-mixin-probe/LF-PROBE-RESULTS.md`。
  - 两级保留：裁剪只把结论推向保守，`forgottenWriters` 可观测；`GenerationalReplayGate` 对裁剪过的键
    拒绝而非放行。
  - `ScopeVerdicts`：空集放行带加载前沿时间戳，前沿推进/进入保守态/被裁剪即失效，与 Changeset 窗口同源裁剪。
  - 动态重定义自成一代（`roundId = "dynamic:<fqcn>"`，成功/失败/no-op 三种状态转移），
    单类批次上下文在 `InitFix.transform` 之前开启、最外层 `finally` 清理。
  - 偏移索引改按加载前沿门控；`WorkspaceRawIndex` 提供按需 Raw 查询（懒加载 + 批内复用 + 找不到/歧义 fail-closed）。
  - `remold.util.Names` 收敛类名形态转换，配只减不增的守卫基线。

- **代际对账接进重放决策（B2 消费侧）**：新增 `remold.vcs.GenerationalReplayGate`，把
  `GenerationalFieldLedger.resolve` 的结论翻成"这一轮这条字段还写不写、比较侧用什么期望、写入侧写什么值"。
  - 三种结论：`OBLIVIOUS`（索引里没有这条键的代际证据 → 沿用当轮 `ClassDiff` 的一对初值，与引入前逐字节一致）、
    `FACT`（`EXACT`/`CHAINED` 且形态/口径/描述符全过 → 期望与写入值都取自**同一条**事实）、
    `REFUSED`（窗口外、不连续、无字面量、形态非规范、`algoVersion` 不同、描述符不符 → 不写、不记"已应用"）。
  - **只在回退上下文里改判**：HEAD 是回退代，或该键还欠未闭环债务。否则正向代会被顶成"期望晚一代"，
    首次漂移之后每轮都判不命中——这是本批次实测到的实现缺陷（夹具每轮产一条事实时，堆值从第 3 轮起停滞）。
  - `L1` 的台账键改用字段的**声明类**（与 `l1ReplayFact` 的 `ownerClass` 同源）；运行期记账所需的 owner
    随 `PendingPatch` 传到 `applyPatch`，否则消费侧永远查不到这条事实。
  - 字面量只解析规范形态（`FLOAT_BITS`/`DOUBLE_BITS` 的 `0x%08x`/`0x%016x`），解不出来即 fail-closed，
    不回退到十进制反推。
  - 验收：`GenerationalReplayGateTest` 12 例 + `GenerationalReplayWiringTest` 4 例（真实 `InitFix.transform`，
    无 DCEVM）+ `vcsA14Probe` 33/33（JBR 21 DCEVM）；变异 9 处击杀。

- **`PatchReport` 增加运行期重放结果与闭环读数**：条件 CAS 未命中的重放字段记 `skipped: ...`（不再冒充
  `replayed`）、发一条点名字段的 warn、并把债务落到 `GenerationalFieldLedger.markUnclosed`（**不**复用瞬时补丁槽
  `PENDING`——那里带 5 分钟 TTL，且 `PendingPatch` 不得持 `Class` 强引用）；`@RemoldReinit(OVERWRITE)` 或显式重建
  真的写入后 `markClosed` 并在新增的 `PatchReport.recoveredFields()` 里记 `recovered: overwrite`。

- **`:tests:vcsA14Probe`**：真机链路探针（JBR 21 + `-XX:+AllowEnhancedClassRedefinition` + 真实回退）。
  六轮夹具：基线 → `L1` 漂移（`-0.0f` 的位模式与 `Z/B/S/C` 写进存活实例）→ 无关类推进链 → 前向回退到目标代
  → 同字段再漂移（`-Dremold.vcs.eff_bytes=0`，断言 Eff 确实被淘汰）→ `@RemoldReinit(OVERWRITE)` 恢复。
  断言落在业务终局：堆值、`PatchReport` 条目、warn 文本、台账债务。

- **`:tests:vcsLedgerGcProbe`（台账真实填充的内存读数）**：`VcsGcBaselineProbe` 新增
  `-DvcsGcProbe.ledger=true` 模式，每轮多一次匿名子类的初值漂移，于是每代都带一条真实 `L1` 事实；
  窗口设为 8 以便在 30 轮内看到索引淘汰。读数与边界见 `docs/vcs/06-b1-gc-baseline-readings.md` §9。


- **正向代被代际事实顶成"期望晚一代"**：`resolve()` 给出的 `(oldLiteral, newLiteral)` 描述的是**上一代**的那次漂移，
  用它顶替当轮 `ClassDiff` 会让期望永远落后一代——首次漂移之后每轮条件 CAS 都不命中，重放从第 3 轮起彻底停滞
  （实测：`accepted` 计数停在 1、堆值停在 2）。现在只在回退上下文里改判（doc 20 §3.1 的口径）。
- **`L1` 事实的台账键与消费侧查询的类不一致**：`l1ReplayFact` 的 `ownerClass` 是声明类，而消费侧原先用匿名宿主查，
  因此永远查不到；同时运行期跳过记账若用宿主键，`OVERWRITE` 闭环也永远匹配不上。
- `Resolved` 带上 `desc` / `algoVersion` / `targetGeneration`，`resolve` 在形态判断之前先拒跨口径事实；
  新增 `Resolution.REFUSED_LEGACY_VERSION` 与 `isUnclosed(loader, class, field)`。


- **修复：未闭环字段会把上一代的"理论初值"当成实际值写回**（PR #24 review 发现）。条件 CAS 被跳过、
  字段留作未闭环之后，下一轮普通更新会拿"那一代记下但从未写进堆"的 `ReplayFact` 当期望：实例堆值恰好
  等于它的 `oldLiteral` 时 CAS 命中，于是把**上一轮的旧初值**（例如 5）写进堆，看着成功、实际倒退。
  - `InitFix.gateGenerationalReplay` 现在对"欠债且**没有任何确认写入**"的键一律 fail-closed：不取期望、
    不写、债务保留，报告记 `rejected:` 并点明恢复路径；"确认写入"的唯一可信来源是运行期落账的
    `REINIT_APPLIED` 行（`written…`）。L1 与 A 两档同一条判据。
  - 顺带补齐两处口径：`recordLedgerFacts` 不再跳过 `loader == null`（否则 bootstrap 槽永远填不上，
    与消费侧不对称）；字段从新布局消失时释放它的代际债务（未闭环债务不随窗口淘汰，泄漏即为永久）。
  - 验收：`GenerationalReplayWiringTest`（无确认写入必拒）、`BootstrapLedgerSymmetryTest`、
    `GenerationalFieldLedgerTest.debtIsReleasedWhenTheFieldIsGone`；变异：去掉 fail-closed 判定 → 用例红。

- **修复（PR #24 review follow-up）**：两处口径。
  - 「确认写入」改为按**代**判据：只认待对账那一代自己的 `REINIT_APPLIED` `written` 记录。回退保留更早的
    代，若按"历史上任何一代写过"判定，旧代记录会给一条从未写成的事实背书，未闭环误写会重新出现。
  - 字段被删除时的债务出账改挂**结构信号**（`diff.changedFields` 的 `- name`），按 `(loader, 声明类, 字段)`
    精确释放。此前的调用点在 `pendingLedger` 重试分支里，而 L1/A 档债务根本不走它（等于死代码）；按字段名
    跨整个 loader 匹配还会误删别的类同名字段的债务。
  - 验收：`RemovedFieldDebtTest`、`GenerationalReplayWiringTest.anOlderConfirmedWriteDoesNotVouchForALaterSkippedGeneration`。

- **代际字段台账（B2 存储层）**：新增 `remold.vcs.GenerationalFieldLedger`，把 `replayFacts` 按代坐标索引起来。
  - 键 = `(loaderScope, 内部名, field)` + `GenRef(seq, changesetId)`，scope 取 `AlignmentMetaStore.loaderScopeId`，
    与 `Changeset.loaderScope` 同源；`changesetId` 留作校验位，防止"同 seq 不同代"被当成同一条事实。
  - **两类保留策略不共用一个窗口**：未闭环债务（判过 `MISS_NO_FACT` / 写入失败的字段）不被 Changeset 窗口淘汰；
    历史索引跟随 `ChangesetLog.window()`，没有第二个旋钮。
  - **拒绝而不是补正**：`vcs=1` 旧口径与"`FLOAT_BITS`/`DOUBLE_BITS` 配十进制字面量"的记录一律不索引并计数，
    绝不在台账侧把十进制补成位模式（那等于伪造事实）。
  - 回退提交后 `seq > target` 的事实与 `REINIT_APPLIED` **整体作废**（宁可多写一次，不留过期值）。
  - 槽用 `WeakHashMap` 弱键挂 loader，值只含字符串/标量/枚举，不持 `Class`/`ClassLoader`/字节数组。
  - 验收：`GenerationalFieldLedgerTest` 9 例；`./gradlew check` exit 0。

- **`replayFacts` 两侧统一原始位模式口径**：`L1` 档新侧原先记录的是十进制渲染文本，而旧侧是原始位模式。
  `float`/`double` 的 `-0.0` 与 `0.0` 渲染相同、NaN payload 全部渲染成 `NaN`、十进制还带舍入，
  因此这类字段的多代重放事实上不可用。现在 `InitializerReplay.ReplayField` 携带新侧自然值
  （`newExpected`），`InitFix.l1ReplayFact` 两侧都从字节码常量取位模式；`newText`/`oldText` 降级为
  纯人读列、不参与对账。`Changeset.currentAlgoVersion()` bump 到 `vcs=2`（版本参与 `id` 预算），
  让旧口径记录可被识别并按非规范记录 fail-closed 拒绝，而不是被当成同口径数据消费。
  验收：`ReplayFactsFormatTest` 5 例。

- **字节码回退执行（B1）**：`ChangesetLog` 学会把「退回到第几代」算成字节计划并落地。
  - 目标字节集合按区间取：`(target, HEAD]` 内被改过的每个类，取其在 `seq <= target` 的最新 Eff；
    若该类首次进入链就落在被回退区间，则退回 `Eff_0`——首次进链那一轮之前冻结的基线字节。Eff 字节
    按内容寻址保存在有预算的池里（`-Dremold.vcs.eff_bytes`，默认 16 MiB），预算淘汰或超单条上限即
    整体拒绝并报 `NOT_REVERTABLE`，不做事后补一半。
  - 回退以「前向提交」落地：追加 `seq = HEAD + 1`、`parent = HEAD.id`、`revertedToSeq = target` 的新代，
    不倒拨 `seq`、不造分叉，离线链式导出保持线性。
  - 执行受 `-Dremold.vcs.revert`（默认关）约束；开启后走真实 `redefineClasses`，失败即整组不生效、链不前进。
    成功后把 `AlignmentMetaStore` 工作头切回目标代（`hasGeneration` / `restoreHead`），否则下一次正常热更
    的 Run R 会拿刚被退掉的坏代当基线。
  - 语义边界：回退只承诺「未来正确」——结构与字方法体回到目标代，已经写进存量实例的字段值保持现状，
    并记一条 warn 说明该堆事实。
  - 顺手补的缺口：没有 lambdas 的类原先根本不进 `PENDING_VCS`，既没有提交刻度也无法被回退；现在它们
    同样产生刻度（由回退探针发现）。
  - 验收：`ChangesetRevertTest` 7 例、`vcsRevertProbe` 21/21（JBR 21 DCEVM），变异 5 处击杀。

- **字节码 Changeset 提交刻度（commit tick）**：新增 `remold.vcs.Changeset` 与
  `remold.vcs.ChangesetLog`，把「一轮热更最多一个 Changeset」落成可查的代际链——每 scope 一条链，
  `seq` 单调不复用、`parent` 串成链，跨 scope 拆分的多条 Changeset 共享 `roundId`。
  - `VcsCommitGate` 仍只放行整批生效的轮次：被评估拒绝、部分类 redefine 失败、整组回滚、
    `LAMBDA_STRICT` 拒绝的轮次不分配 `seq`、不推进 head，只在诊断侧累加 aborted 计数——aborted
    刻意不立链节点，否则回退侧要额外处理第二类节点。
  - 窗口 `-Dremold.vcs.changeset_window` 默认 **32**：与 `HISTORY_PER_CLASS = 8` 对齐，典型调试会话在
    3～4 个互依赖类之间轮流改（`8 × 4`）时不会出现「类字节仍在单类历史上限内、对应 Changeset 先出窗」
    的错配；Changeset 不持字节也不持 `ClassLoader`，该窗口的堆占用可忽略。
  - `manifest`（批次分析快照：宿主拓扑序、字段级有向边、带枚举拒绝码的节点、候选字节缺失类）与
    `replayFacts`（提交级初值事实，`float`/`double` 存原始位模式、`REINIT` 档只记 `scope`/`mode`）
    作为独立字段随提交点一并固化，不塞进「每类一档」的 `entries`；空边集仍是合法提交，否则该类的
    Raw/Eff 变化没有提交坐标、后续 `parent` 会断层。
  - 三级可用性 `ADDRESSABLE` / `REPLAYABLE` / `REVERTABLE` 显式承诺回退能力：目标代达不到 `REVERTABLE`
    时拒绝执行并报 `NOT_REVERTABLE`，不做「缺类的半吊子回退」。
  - 单阶段与两阶段的字段状态时序差异写进 `advisory.patchTiming`（`AFTER_COMMIT` / `BEFORE_COMMIT`），
    `HEAD` 语义仍固定为「redefine 已提交（结构 + 字节）」；字段补丁结果继续走独立可变旁路，不参与
    `id` 计算与 `HEAD` 推进。
  - 规格见 [`docs/vcs/01-bytecode-changeset-vcs.md`](docs/vcs/01-bytecode-changeset-vcs.md)
    §2.1.1～§2.1.3 / §3.8 / §6.3；单测 `ChangesetTickTest` 14 例、`ReplayFactLiteralTest` 4 例。

- **PR4-A：跨类批次字段依赖按 `(Class, Field)` 收敛并在宿主拓扑序上执行**
  （`InitFix`、`InitFixBatchGraph`、`HierarchyTreeOracle`、`RemoldAgent`）：热更批次里「类 X 的新增字段
  由类 Y 的初始化式读取」这种情况不再按单类孤立处理。
  - 同批**最终对齐字节**按 ClassLoader 隔离成一份只读视图（`beginBatchBytecodeView` /
    `setBatchDefinitions` / `endBatchBytecodeView`），供离线层级、Nest 与 `@RemoldReinit` 作用域分析
    读取；候选类若字节缺失或不可安装一律 fail-closed，不回退到全局旧缓存。
  - 跨类依赖图按字段节点构建（`InitFixBatchGraph`）：读本批新增/待补字段才成边，读旧字段与已确认的
    T0 零值字段不成边；`GETFIELD`/`GETSTATIC` 按描述符区分静态性与真实声明；loader 身份参与节点键。
  - 收敛在发射前一次算清（`convergeBatch`）：跨类拒绝只落到精确下游字段并在剔除后重跑本地闭包；
    宿主级环与矛盾交错保守拒绝，同批无关字段仍可补。
  - 单阶段与两阶段 Stage B 都按宿主拓扑序执行（`orderBatchHosts`），同类融合字段循环不被拆分。
  - 运行期 prerequisite 失败只跳过精确下游字段，上下游各自记入 `FieldLedger`；`@batch:` token 只作
    内部依赖键，不写进台账字段名。
  - 批次视图保留候选类**身份**而不只是已安装字节：被布局门/注解门挡掉的类仍是候选，其字节缺失时
    相关下游字段一律拒绝，绝不回退全局旧缓存（`setBatchDefinitions` / `finishBatchTransforms` 不再丢弃
    批次开始时登记的候选键）。
  - 宿主拓扑输入全程保持插入序（不再经 `Set.copyOf` 打乱），同一 JVM 多次运行与跨进程排查得到相同顺序。
  - 两阶段路径不再提前清空批次视图（原先清在 `applyTwoPhase.finally`），混合批次仍能保持跨类顺序。
  - 跨类拒绝提前到类内闭包**之前**执行，拒绝一个字段后 `while (changed)` 会把读它的类内下游一并收敛，
    不再出现「读着未补字段却被放行」；`closureViolation` 仍是出口主防线。
  - 跨类图只收真正的跨类边（跳过 `owner == 本类`）：类内依赖继续由本地闭包/拓扑负责，避免自读被当成
    自环误杀、以及普通类内依赖被挂上多余的 `@batch:` 令牌。
  - 运行期跨类跳过的台账原因合并批次令牌并显示成 `Host.field`（历史实现只合并本地集合，永远记成
    `dependency failed: []`，丢掉前置宿主的归因）。
  - 不变量 1 恢复原契约：未初始化宿主静默跳过，**不**记账也**不**发布失败令牌——它的新 `<clinit>` 会在首次
    访问时执行，牵连下游会把本可正确初始化的字段永久留在默认值。
  - 验收：`crossClassInitFixProbe` 28/0（JBR 21 DCEVM；单阶段与两阶段各 14 项——逆序输入跨类静态初始化、
    运行期 prerequisite 失败只跳下游且台账点名前置字段、未初始化宿主静默跳过；两阶段的失败注入走阶段 A
    保留的旧方法体）、`twoPhaseProbe` 72/0、`initFixOracle`、`check`；单测 `CrossClassInitFixTest` 6 用例 /
    `InitFixBatchGraphTest` 6 用例；变异 9/17 击杀（战役台账 5/12，两轮评审修复中手工复现 4/5）。
    已击杀：禁用同批 overlay、打乱宿主顺序、去掉运行期失败 token、去掉循环拒绝、去掉跨类边收集、
    去掉候选字节缺失 fail-closed、禁用跨类拒绝、把类内边灌进跨类图、未初始化宿主重新记账。
    存活 6/17 属三类：重复试探同一变异点、改到不可达 helper、`test_cmd` 未包含目标断言所在文件。

- **PR3：活的 lambda 对齐改走 `R_prev ↔ R_new`（Run R），`Eff_prev` 降级为继承来源**
  （`LambdaAligner`、`AlignmentMetaStore`、`RemoldAgent`）：活体路径不再拿被幽灵桩 / 捕获桥 /
  避障自造名污染的上一轮生效字节去配对，配对基线改为元数据里保留的 Raw_prev 字节；幽灵桩、保留体、
  捕获桥仍从 `E_prev` 字节枚举（`OrphanBodyRetention` 存活重验与 `BRIDGE_REPOINT` 目标重指向不变），
  命名池取「Raw 侧 + Eff 侧 + Meta 三源并集」。
  - `AlignmentMetaStore` 每代保留 `rawPrevBytes`（预算 `-Dremold.vcs.meta_blob_bytes`，默认 16 MiB
    全局 + 每类 256 KiB；超预算丢字节保哈希 → 次轮该类 fail-closed 走 Run E 并 `runRGate=NO_RAW_PREV`），
    匹配改用 SHA-256：`E_prev` 指纹定代际身份（G1），`preAlign` 指纹定树身份与 blob 完整性（G2），
    32 位 `Arrays.hashCode` 降级为预筛。
  - 三道整类准入闸门（G1 代际身份 / G2 源码侧配对 / G3 继承集可枚举）任一不过即整类回退 Run E，
    禁止部分继承、禁止用近邻代顶替。
  - `AlignmentResult` 新增诊断读数 `baselineTree`（`RAW_PREV` / `EFF_FALLBACK` / `NONE`）、
    `runRGate`（`PASSED` / `META_OFF` / `NO_ENTRY` / `NO_RAW_PREV` / `RAW_PREV_MISMATCH` /
    `TRANSLATION_INCOMPLETE` / `EFF_UNREADABLE`）、`positionalFallbacks`、`rawToEffKeys`；
    store 侧 `blobBytes()` / `droppedBlobCount()`。读数不参与产物，只作可断言判据。
  - 修掉活体路径的 loader 缺失：`RemoldAgent` 调 `LambdaAligner.align` 的 5 参重载未传 loader，
    导致 `AlignmentMetaStore.headMatching` 只命中 bootstrap 槽（开关打开也永远取不到元数据）。
  - 规格：`docs/vcs/03-live-raw-to-raw-alignment.md` 新增（双跑道、闸门、继承集枚举、指纹分层），
    `docs/vcs/01-bytecode-changeset-vcs.md` §2.5 修掉「永不用 Raw 当 oldBytes」与「活体路径是
    Raw↔Raw」自相矛盾。


- **按 blob 内容寻址的派生数据缓存（PR2）**：新增 `remold.vcs.DerivedDataCache`
  （键 `(kind, SHA-256(blob))`，双预算 LRU；值必须不可变且不得持有 `Class`/`ClassLoader`/`ClassNode`；
  提供 `-Dremold.vcs.derived_cache`（默认 `true`）与 `-Dremold.vcs.derived_cache_entries` /
  `-Dremold.vcs.derived_cache_bytes` 两个预算覆盖口）。缓存的是**单份 blob 的纯派生量**，不是
  `align()` 整包结果（后者还取决于 `inventedOldNames`、外部匿名类字节、策略开关与 `LAST_RESULT`
  副作用，两端哈希做键会静默错配）。
  - 对齐侧：按 `(blob, 方法 name+desc)` 缓存 `findConsumers` 的 ASM `Analyzer` 数据流结果，值按
    **指令流下标**对齐（命中后在本轮新解析出的 `AbstractInsnNode` 上按下标重建，长度不一致退回重算），
    设计级变异开关 `ACTIVE_MUTATION` 非空时旁路缓存；同轮实测该数据流占 `align()` 耗时的 89～92%，
    真实批次形态（旧侧命中、新侧未命中）端到端 1.52×（k=8 类）/ 1.77×（整语料）。
  - 位点预判：方法体内没有"本类 lambda 调用位点"（`invokedynamic` 指向本类合成方法，或直接调本类合成
    方法）时，既不跑数据流也不写入缓存条目。实测每类 `align()` median 2.02→**1.01 ms**、全命中时的
    缓存条目 4654→**495**、字节占用 2554→**588 KiB** —— 这部分收益与缓存无关，属"不再对无用方法做分析"。
  - 读者侧：`RemovedMemberReaders.describe` / `refs` 按 blob 缓存类型世界与常量池引用（pre/post 两个
    世界共用同一条目），整语料重扫 2.4×～3.3×（口径敏感）。
  - 等价与判定力：`DerivedDataEquivalenceTest` 断言缓存开/关的产物字节、`AlignmentResult` 全字段、
    换序遍历（`TEST_REVERSE_GROUP_ORDER`）全部相等，并要求缓存**确实命中**（防空转绿）；键维度按
    `(blob, 方法 name+desc)` 逐条核对（名字键必须查不到、无位点方法不占条目）；另用定向夹具钉住
    "预判偏窄"（方法体直接调用本类合成方法也算位点）；
    `DerivedDataBench` 给出同轮 min/median/max 与预算边界读数。
  - 预算默认按实测校准：**条目预算必须覆盖一轮工作集**，否则 LRU 每轮把上一轮条目冲干净、命中率
    退化为 0（实测见 [`docs/vcs/02-derived-data-cache-probe.md`](docs/vcs/02-derived-data-cache-probe.md)）。
    默认条目上限由 512 提到 16384，字节上限保持 8 MiB —— 内存上限由字节预算承担。
  - 规格见 [`docs/vcs/01-bytecode-changeset-vcs.md`](docs/vcs/01-bytecode-changeset-vcs.md) §3.7。

- **字节码 Changeset 旁路记录（PR1）**：新增 `remold.vcs.AlignmentMetaStore`（按
  `(loader identity, 类名)` 记录每一代"实际进 JVM 的字节"与对齐契约字段；loader 弱键槽 + 单调 `long` 代号，
  head 不随历史预算淘汰、loader 回收即清理）、`remold.vcs.BytecodePack` 离线回放包
  （`-Dremold.vcs.pack_dir`）与 `remold.vcs.VcsCommitGate` 批次原子判据。记录点位于 `RemoldAgent`
  的最终重定义成功之后（两阶段只在 Stage C 生效后记一次），对齐期 `LambdaAligner.align()` 恢复为只读。
  默认 `remold.vcs.enabled=false`，关闭时零行为变化；`LambdaAligner.META_SOURCE` 保持默认 `false`。
  规格见 [`docs/vcs/01-bytecode-changeset-vcs.md`](docs/vcs/01-bytecode-changeset-vcs.md)，
  E2E 见 `tests/src/VcsPackProbe.java` / `tests/src/VcsTwoPhaseProbe.java`，由 CI 的 `test-dcevm` 任务
  （JBR 21 DCEVM）执行。

- **Gradle 构建完成 marker（build-trigger 快路径）**：`classes` 任务结束时由插件原子写入
  `<buildDir>/remold/build-trigger`（`-Dremold.agent.build_trigger_file` 注入），agent 收到后立即触发本批热更、
  取消尚未到期的 `fileShakeMs` 兜底等待；marker 之后才到的同批事件按磁盘指纹跳过（no-op 批次，不产生
  redefine/回调）。`fileShakeMs` 语义与默认值（800）不变，无 marker 的写入路径（IDE 直接 `Ctrl+Shift+F9`、
  手写 `-javaagent`）行为与旧版本一致。Gradle DSL：`buildTrigger`（默认 `true`，设 `false` 关闭）。
  契约见 [`docs/runtime/01-build-trigger-mode.md`](docs/runtime/01-build-trigger-mode.md)，实测读数见
  [`docs/runtime/02-build-trigger-probe.md`](docs/runtime/02-build-trigger-probe.md)。

- **既有静态字段重写的 A/B 探针**（`tests/static-rewrite-probe/`）：同一份"运行时初始化的
  `static final` 引用字段"在单阶段（redefine → Unsafe patch）下，patch 后已编译热读者仍读到旧值；
  在模拟两阶段（Stage A → patch → Stage C）下，阶段 C 的第二次 redefine 把读者退优化，采样立即
  读到新值。用于支撑两阶段触发判据的扩展与回归。

### Changed

- **`pending-lifecycle` 载体的新鲜度判定改用 build-stamp**：原先由 `find core/src -newer` 的 mtime 决定
  要不要重建、并隐含地决定结果；现在从**运行中实际加载的产物**（`CodeSource` 优先、唯一 `-javaagent` 兜底）
  读 `META-INF/remold-build-stamp` 并与 workspace 比对，`FRESH` 才继续，`STALE` / 定位不到一律拒判。
  mtime 降为诊断（`diagnostic:` 行），只保留"看起来陈旧就重建一次"的兜底，且**重建后重新读 stamp 再判**。
  四类交叉对照（stamp 对错 × 加载产物是否为磁盘上那份）实测通过，其中"stamp 对但加载了别的产物"判
  `STALE(product)`——只信任期望路径的门在这一格会假绿。原有两条 mutation 在新门下重跑仍双双 KILLED，
  旧结论不追认为 stamp 已验证。读数见 `docs/adversarial/20-pending-lifecycle-stamp-gate.md`。

### Changed

- **CI-X01 Full 层不再静默失败**：`adversarial-full.yml` 增加失败告警步骤——固定标题
  `[ci] Adversarial Full failure`，**先按标题 search 再 comment/create**，因此整层只维护一条 Issue；
  正文带被验证 SHA、失败探针、step outcome、run 链接与五档计数，权限只加 `issues: write`。
  探针结果改为五档（PASS / FAIL / INCONCLUSIVE / ENV_SKIPPED / PROBE_UNREACHABLE），通过率分母只含 PASS+FAIL；
  **未声明环境未覆盖的 skipped 一律判 `PROBE_UNREACHABLE` 并让该次运行判 FAIL**，不与 `ENV_SKIPPED` 合并；
  产物身份不明（`stamp.absent=true`）时 PASS 降级为 `INCONCLUSIVE`。`verify-ci-gate.py` 新增 6 条负对照
  （共 23 条）守住这些性质。对账与未真机验证清单见 `docs/ci/ci-x01-verification.md`。

### Changed

- **`docs/status.md` §5 拆成"活跃待修债务 / 已接受物理边界"两栏，并登记 V3 S41 的已接受边界**：
  原 §5 是一长串混排的"风险 N"小节，读不出哪些还在还债、哪些是上游/平台限制。现按判据
  **"能不能通过改 Remold 代码修掉"**分栏：能修且已有明确动作的进 `5.1 活跃待修债务`，成因在上游行为、
  语言/平台语义或修复代价已否决的进 `5.2 已接受物理边界`，判不出归属的按最近一次实测结论落到 5.2
  并注明依据；风险编号与正文内容不动，只调整位置与层级。风险 13 / 15 / 16 保持"待修"口径，小节里
  标"修复进行中，见 v0.2.9 批次"。
  另登记"无绑定方法引用跨代配对"（`String::toUpperCase` → `String::trim`）为已接受边界：V2→V3 配对
  已正确（`:L3` 保留、`FAIL=0`），剩余差异在捕获值/方法引用目标层面，`RemoldLambdaRegressionTest`
  现分布 `PASS=69 / KNOWN-GAP=15 / FAIL=0`；因无稳定的跨代身份判据，硬配会重新引入静默错配，暂不修。

- **Lambda 对齐新增"内容证据"（callee overlap）**：位置同名只说明编译器把两个 lambda 排在同一序号；
  删除 `$0` 改写 `$1` 与删除 `$1` 改写 `$0` 是镜像编辑，只按序号配对必然有一种会错。现在从方法体收集
  非合成被调目标（`owner#name+desc`，不绑 opcode，兼容 JDK 8 `INVOKESPECIAL` 与 11+ 私有/父类调用），
  在 Pass A / Pass B 的**合法候选**内择优：只有当某候选的交集**唯一、严格最大且为正**时才覆盖同名优先；
  平票 / 零交集 / 单候选一律退回既有规则（`isSameNameEvidence` → `hasSameExplicitConsumer` → 原顺序）。
  样板调用（`Object.<init>`、`Objects.requireNonNull*`、`Intrinsics*`、装箱拆箱）先过滤；`Object#toString`
  刻意保留，改用"单条共享调用须来自非通用库 owner"的门槛控噪。

  `CompeteDeleteTest` 里原本"固化误绑缺陷"的基线（注释写明限制消失时必须变红）确实变红，已改为断言
  修复后的行为，并把业务内容断言（`tagA`/`useA` 不得出现）排在结构断言之前。

- **Run R（活体 `Raw_prev ↔ Raw_new` 对齐）转正为默认启用**（`LambdaAligner.META_SOURCE`）：
  去掉了 `poc` 前缀的语义负担，配套急停开关 `-Dremold.agent.lambda_raw_alignment=false`；
  判定优先级为「急停 → 兼容旧 Property `-Dremold.poc.meta_source` → 默认 `true`」，因此照抄旧文档里的
  `-Dremold.poc.meta_source=true` 不会覆盖急停。真正的灰度粒度是按类的：元数据缺失或 G1/G2/G3 任一闸门
  不过，该类整类回退旧路径（`Run E`），回退原因由 `runRGate` 可观测，不存在部分继承。


- **Run R 的真实规模读数与一处结论更正**（`tests/src/Pr3RealWorldReadingsProbe.java` + 实测记录
  `docs/vcs/04-raw-to-raw-realworld-readings.md`）：在本仓库两个发布点的真实字节（415/417 类，取样 400）
  上双开关全开实测——① 命中 `forceStaticLambdas` 的类 **7/7 全部 `PASSED`**，全语料 `RAW_PREV_MISMATCH` 为 **0**
  （`preAlign` 取自归一化之后，两侧指纹同源），因此 G1 **不需要**比对转换前后双校验和，此前"归一化会导致整类回退"
  的说法按读数更正；② `Raw_prev` blob 满载 2,389,448 B（16 MiB 的 14.2%）、`droppedBlobCount=0`，平均每类 ≈5.97 KB，
  64 KiB 对照档掉 5 类且全部落 `NO_RAW_PREV`（降级可观测）；`commit` 每类 median 0.30 ms / p90 0.65 ms；
  ③ `positionalFallbacks` 在本语料 Run R 侧为 0，唯一一例位置兜底出现在 Run E 侧且落在缺 LVT 的类上。
  真正压低接合率的是"没有本地 lambda 槽位"的类（`TRANSLATION_INCOMPLETE`），含 lambda 站点的类接合率 50/62（80.6%）。


- **native 构建统一到 zig 0.17.1，linux-x64 也改由 zig 交叉编译**（`scripts/build-native.sh`）：
  链接步骤从 `zig cc` 换成 `zig c++` 驱动（`tool.cpp` 现在用到 `std::vector`/`std::expected`，
  目标文件里有 `operator new/delete`、`__libcpp_verbose_abort` 这类 C++ 运行时引用，C 驱动链接在
  macOS dylib 上会直接报 undefined symbol）。产物因此静态链入 zig 内置 libc++，不再依赖宿主
  `libstdc++.so.6`/`libgcc_s.so.1`；linux 目标钉住 glibc 2.17 下限。`core/libs/` 下的
  linux x64/aarch64、macOS x64/arm64、Windows dll 五个产物随之重建。
- CI 的 native 产物上传改为 `if: always()`：ABI/仓内同步校验失败时也带走刚编出的产物，
  否则 Android 产物（只能由 x86_64 + NDK 编）无法回灌进仓库。
- `scripts/build-native.sh` 支持 `ANDROID_CXX` 覆盖 Android 交叉编译器：NDK 自带的
  `prebuilt/linux-x86_64` 里的 clang 在 aarch64 宿主上无法执行（Exec format error），
  用本机 clang 驱动同一份 r27c sysroot 的 wrapper 即可产出**导出符号与 NEEDED 完全一致**的
  `libtoolarm64.so`（实测与 CI 用 NDK clang 编出的导出集合逐项相同）。


- **批次级单次堆遍历：同一批 K 个类的存活实例收集从 K 次全堆扫描收敛为 1 次**
  （`core/cpp/tool.cpp` + `LibTool` + `InitFix` + `RemoldAgent`）：
  - 新增 `LibTool.getInstancesBatch(Class[])`（native `nGetInstancesBatch`）。归类靠 JVMTI class tag：
    先 `GetLoadedClasses` + `IsAssignableFrom` 给每个已加载类算出"命中哪些 target"的掩码（**多态等价性
    由这一层保证**——不在 targets 里的已加载子类/接口实现同样打上祖先位），只给命中类打 tag，再用
    `IterateThroughHeap(JVMTI_HEAP_FILTER_CLASS_UNTAGGED)` 让 HotSpot 在进回调前过滤掉无关对象；
    回调里只做纯 native 计算，不调 JNI。全部 target 零实例时直接跳过 `GetObjectsWithTags`，
    也不产生任何对象 tag 清理遍历；搜索 tag 数 = 真正命中的组数。
  - 接合点在 `InitFix.beginBatchInstanceCollection`（两阶段 Stage B 与单阶段后处理两个补丁循环都接上）：
    收集发生在**重定义生效之后、补丁执行之前**（提前收集会漏掉窗口期新建实例），每个宿主在自己的
    `applyPatch` 里消费自己的切片，`StageBInstanceCache` 语义不变。K 低于
    `InitFix.BATCH_HEAP_SCAN_MIN_TARGETS = 8` 时一律走原逐类路径（一次批遍历 ≈ 9 倍单类遍历，
    小批次批收集是净亏），K=1 零额外开销。
  - 降级：旧 native 库缺导出符号（`UnsatisfiedLinkError`）或 native 返回失败 → 整体退回逐类
    `getInstances`（结果相同、遍历次数回到 K 次）；无 native 时退回 `InstanceTracker` 既有路径。
    基本类型镜像/数组类拦截、`g_heap_mutex` 原生锁、临时 tag 全清三条约束原样保留；
    target 是 `java.lang.Class` 或数组类超类型时整体退回逐类路径（class tag 编码不可用）。
  - D3：新增 `LibTool.hasLiveInstancesBatch(Class[])`（只判定存在性、全部 target 都见到实例即
    `JVMTI_VISIT_ABORT` 早停）。布局门在批次上下文里第一次未命中缓存时对整批做一次遍历并填满
    `LIVE_INSTANCE_CACHE`，消除"同一批 N 个零实例类 ⇒ N 次全堆扫描"。它只回答"有没有"，**不**把
    重定义前的快照留给 `applyPatch`（两次遍历的语义边界见规格）。
  - 取证：`LibTool.heapWalkCount()`（native 真实计数）+ `tests/src/InitFixBatchScanProbe.java`
    （`[0]` 最小复现、K=1/4/8/16/64 开/关的 collect 与全流程 min/median/max、遍历次数
    K→ceil(K/16)（单块 K≤16 时恰为 1）、`[5]` 大堆对照、真实活实例的
    `SELF` vs `INCLUDE_SUBCLASSES` 终局断言）+ `tests/src/BatchHeapScanEquivalenceTest.java`
    （批收集 vs 逐类的集合等价门禁、无脏 tag、K=1 单次遍历）+ `remold.BatchLivenessPrefetchTest`
    （批次存活探测 1 次 vs 逐类 K 次，带去触发对照）。
  - 实测（同一进程、逐轮交替、21 轮，本机 aarch64、JDK 25.0.4.1）：K=8 collect median
    93.6→45.6 ms（full 97.6→47.8 ms）；K=16 collect 145.0→52.4 ms（full 151.0→64.1 ms）；
    K=64 collect 632.3→268.9 ms（full 656.8→278.9 ms，4 次遍历）；K=4 与 K=1 不接合。
    开/关对照（`-Dremold.agent.batch_heap_scan=false`，`PatchReport` 与写入结果逐项等价、关掉后遍历次数
    回到 K 次）；大 heap 对照（20 万无关对象 + 每类 20 实例）：K=16 批 97.9 ms vs 逐类 197.3 ms，K=64
    批 357.9 ms vs 逐类 779.6 ms，结果与逐类**逐项相等**。
  - 规格见 [`docs/initfix/05-jvmti-heap.md`](docs/initfix/05-jvmti-heap.md) §「批次实例收集」。

### Fixed

- **Stage A 把本轮未提交的已加载宿主误判为"半生效"（L18 V3 假回滚）**：
  `TwoPhaseCoordinator.stageAConsistent` 原先只问宿主是否在 `ok` 中；当 V2→V3 只改最内层
  匿名类体时，外层 local class 已加载但不在本轮 `definitions`，于是被判 host/anonymous mismatch，
  打出 `[HOTSWAP-PARTIAL]` / `ROLLED-BACK-A` 并把已成功的匿名类移出阶段 C。现在把"本轮提交
  Stage A 的类名集合"传入判据：未提交且已加载的 host 保持旧字节是预期状态，不要求出现在
  `ok`；提交了却失败的成员仍按原规则回滚。回归 `StageARequestedScopeTest` 直接驱动
  `redefineStageA`（Method→Local→Anon 形态），去掉 requested 口径即变红；既有
  `StageAConsistencyTest` 的 5 个负例保持绿。规格见 `docs/initfix/04-target-design.md` §阶段 A 一致性。
  外部两套回归同轮读数：`RemoldExtremeLimitsTest` 64 项（59 PASS / 5 KNOWN_LIMIT / 0 FAIL）、
  `RemoldLambdaRegressionTest`（PASS=69 / KNOWN-GAP=15 / FAIL=0）；全量输出中
  `HOTSWAP-PARTIAL` / `ROLLED-BACK` 命中 0。

- **Lambda fallback 的 PUT 字段锚点与 own-class helper 不相交否决（L21/L22）**：
  `LambdaAligner` 现在把同一宿主内**唯一一次** `PUT:owner.field desc` 消费端作为硬锚点：唯一且
  同名时优先于位置同名，两个唯一但不同的 PUT 锚点直接拒绝配对；重复 `PUT`（如 `if/else` 两分支）
  不构成锚点，退回既有证据。`LambdaCaptureBridge` 在多候选歧义时也优先用该锚点，不再被
  `oldSeq.size() != newSeq.size()` 的序号前提挡掉。
  另外在 `fallbackPairingAllowed` 的 `isOrderConsistent` 之前增加窄否决：只有**换名**且双方
  都有本类 private/instance helper 调用、且两个集合完全不交时才拒绝按顺序强配；同名候选默认仍
  视为原地编辑，例外是旧 helper 在新类中已转成 `this::helper` 方法引用（L22：旧 $0 helperC 被
  `this::helperC` 取代）——这时同名也不能偷旧体，必须先 ghost。外部库方法替换、静态包内业务
  helper（Pr3 形态）仍不受影响。测试 `PutAnchorFallbackTest` 9 条，`Pr3JvmEffHashGateTest` 3 条、
  `Pr3RawAlignmentScenarioTest` 8 条与 `SemAssertTest` 8 条保持绿；全量 `check` 1245 用例。

- **子类新增字段遮蔽祖先同名字段时，InitFix 把 DCEVM 迁移复制进来的继承值当成"已被写过"而跳过**
  （`InitFix.detectShadowedAddedFields` / `ClassHierarchyOracle.findInheritedField` /
  `HotswapBridge.KIND_CONDITIONAL_ANCESTOR`）。缺陷现场（外部压力测试，V1→V2 热更）：
  `BaseG0 { int x = 10; int bx = 15; }`、`MidG1 extends BaseG0 { int mx = 31; }`、
  `LeafG2 extends MidG1 { int lx = ...; }`；V2 让 `MidG1` 新增 `int x = 200`、`LeafG2` 新增 `int x = 300`
  （都遮蔽 `BaseG0.x`）。重定义后子类槽位里已经是 `10`（等于被遮蔽的继承值），条件 CAS 以"类型零值"为
  期望值，判定"已有非默认值"→ 跳过并 warn，`mid.x` / `leaf.x` 停在 `10`，由字段算出的 `lx` 也随之错。
  根因是"新槽位一旦有值就一定被人写过"这个隐含前提：字段遮蔽时，DCEVM 的迁移复制会给出一个非默认但
  完全合法的初始状态。修法是在分析期用纯字节码元数据定位**祖先链上最近的同名字段声明**（不含被重定义类
  自身，且按**重定义前**的层级解析：DCEVM 迁移复制的就是旧层级那条声明的值，同一批里中间类也新增同名
  字段时按批次新字节码解析会让比较基准随补丁顺序漂移），把该字段在同实例上的运行时读数作为 CAS 期望值：等于祖先值才按新初值回写；既不等于默认值也不
  等于祖先值（真被写过 / 来源不明）仍跳过并计入 skipped→warn；非遮蔽新增字段完全不变（零值 CAS）。
  祖先声明的**访问权限不是边界**：DCEVM 的迁移复制按 `(name, desc)` 匹配、不区分访问权限，父类
  `private` 字段的非零值同样会进子类新槽，因此 `private` / 跨包包内声明照常采纳，运行期祖先读数走
  完整权限的 `MethodHandles.Lookup`（`IMPL_LOOKUP.findGetter`）；只有**静态性不符**与**不可解析的
  超类链**才 fail-closed 退回原行为并告警，运行期 bootstrap 复核同一口径（链接失败只隔离该字段）。
  同一处还有两个配套修正：其一，遮蔽新增字段**不参与 T0 零值等价判定** —— 存量槽位是继承值而不是
  类型默认值，"显式 = 0"与"只声明不赋值"两种形态都会被 T0 在补丁生成前丢掉，前者现由补丁显式写回
  `0`，后者补一份"压入类型零值 + 写字段"的合成切片；其二，记录一条**刻意保留的保守边界**：同一批
  Stage B 里祖先字段若被 `@RemoldReinit` 先改写成新值，期望值与迁移副本对不上 → 保守跳过（漏补而非
  误写），不改成强制写。实测（JBR 21.0.8 + DCEVM，`:tests:shadowFieldProbe`，三层夹具
  `BaseG0 -> MidG1 -> LeafG2` + 匿名子类实例）：T0 豁免前该组读到 `zero.x=10`（字段被 T0 丢掉，
  槽位停在迁移副本上），豁免后 `mid.x=200`/`mid.bx=15`/`mid.mx=31`、祖先槽位 `10/10`、
  `leaf.x=300`、`leaf.lx=540`、`anon.lx=540`，
  下一轮新增的非遮蔽字段 `v3m=46`/`v3l=586`（匿名实例同样 `586`）；T0 组 `zero.x=0`、`bare.x=0`
  （祖先仍 `10/10`）；private 组 `sub.x=200`（私有槽位仍 `10`）。单测 `ShadowFieldInitFixTest` 22 例
  （遮蔽检测/最近声明类/重定义前层级解析/private 采纳/static·同名异型 fail-closed/超类链不可解析/
  T0 合成切片与"有写指令不合成"负向/发射器接线/运行期 F1·F2·private 私有槽不被写入）；变异检查见
  `docs/battles/` 战报。

- **发布链漏打 `plugin-mc-toast`**：`release.yml` 与 `ci.yml` 的插件打包循环只列了 `arc mixin forge fabric`，而 `RemoldConfigResolver` 已对 Fabric/Forge 默认自动追加 `mc-toast`，`resolvePluginJar` 又优先找本地构建产物——下一版 release assets / `remold-dist` 会缺这个插件，仓库外用户只能落到 JitPack 兜底或直接 `plugin jar not found`。两处循环补齐 `mc-toast`。

- **批实例切块越界（`InitFixRuntimeDriver.nextBatchChunkEnd`）**：步长从 4 放大到 8192 时没有钳到
  `total`。剩余量落在 `(4096, 8192)`（例如 15000 个实例：8192 + 6808）时块尾越过数组末端，生成器
  只判 `localIndex < localTo`，于是每个实例都抛 `ArrayIndexOutOfBoundsException`，连续撞满单字段
  失败配额后把**已经补成功**的字段当成"放弃"；后续无关热更还会经台账回流重跑整批实例，融合批则退回
  `fallbackFusedGroupFrom` 对同一段实例重复做条件 CAS，并打出误导性 `skipped ... conditional write(s)`
  告警。修复为 `Math.min(total, ...)`；回归锁 `tests/src/remold/ref/InitFixChunkBoundaryTest`
  （4096/4097/12288/12289/15000/16383/16384/20481 等边界，断言 `pos < end <= total` 且恰好覆盖全部
  实例一次），去掉钳位即 3 条断言变红。

- **模版冷缓存离线必红：根 `settings.gradle` 的 Mindustry ivy 规则与官方模版不是同一组 artifactPattern**
  （`settings.gradle`）。根构建里的 ivy 仓库原来只有一条
  `.../releases/download/[revision]/dependencies.jar`，而 `mindustry-mod-template/build.gradle.kts`
  用的是官方双条规则（额外一条 `[classifier]` 形态，并按 `mindustryVersion` 分 `latest` / `be` 分支）。
  Gradle 的仓库缓存标识包含 `patternLayout` 的 artifact 集合，于是"根构建联网预热过的缓存"对模版构建
  不可见，模版侧冷缓存跑 `--offline` 直接报
  `No cached version of Anuken:Mindustry:v160.5 available for offline mode`。
  - 归因实验（同一 `GRADLE_USER_HOME`）：先用根的单条规则联网解析 → 用双条规则离线解析**失败**；
    再用双条规则联网解析 → 双条规则离线**通过**；把双条规则去掉 `exclusiveContent` 包装后身份仍一致
    （说明差异只来自 pattern 集合，与 `exclusiveContent` 无关）。
  - 修法：改**根**侧适配官方双条模式（含 `latest` / `be` 的路径分支），模版保持原样——独立用户在线构建
    不受影响。复验：用修好后的根规则联网预热一个全新 `GRADLE_USER_HOME`，模版
    `compileJava --offline` 由"必红"转绿。
  - 注意 `help` 不解析依赖，抓不住这个缺陷；能抓住的是 `compileJava` 这类会解析 `compileClasspath` 的任务。

- **`remold-agent.jar` 静默回落到 JitPack 同版本旧产物：热更"看起来成功"而反射入口 `NoSuchMethodException`**
  （`gradle-plugin/.../RemoldAgentJarCheck.java`、`RemoldConfigResolver`）。已发布的 `v0.2.8` release agent
  jar 实测 Manifest 仍是 `Agent-Class: remold.RemoldAgent` 且 `Remold-Version: 0.2.8`——版本号与期望完全一致，
  于是原有的版本对账（`shouldRefreshAgent` / 同版本比较）分辨不出来，构建照旧用它启动；现象是热更打印成功、
  而依赖新 API 的探针反射 `LambdaAligner.lastResultFor` 抛 `NoSuchMethodException`（假绿）。
  - 新增启动前的结构校验 `RemoldAgentJarCheck`：入口点必须是 `remold.AgentBootstrap`（legacy 形态单独提示）、
    `remold/AgentBootstrap.class` / `remold/RemoldAgent.class` / `remold/LambdaAligner.class` 必须存在、
    `LambdaAligner` 必须带 `lastResultFor`、jar 必须带版本元数据；任一不满足即
    **拒绝启动并给出可操作提示**（`./gradlew :core:shadowJar` + `-Premold.agentJar=<绝对路径>`）。
    有意固定旧版的人用 `-Premold.agentJarCheck=warn`（或 `off`）显式降级，默认 fail-closed。
  - 顺带修掉 detached 坐标缺 `v` 前缀：JitPack 与 `mavenLocal` 的 jitpack publication 都是
    `com.github.I-hope1.Remold:core:v<ver>`，只试裸版本号会无条件落空，把用户推到更旧的 release 下载回退路径。
  - 模版文档补「脱离开发树时如何安全覆盖本地 agent jar」与假绿识别特征（Mindustry 与 Fabric 模版各一处）。

- **修掉「延迟派发落到下一个用例的派发器」导致的顺序相关 flaky**
  （`tests/src/remold/BatchHotpathOptimizationTest.java`）：`RemoldAgent.scheduleDeferredPostRedefine`
  在共享定时器上排 20ms 后 `postToMain`，而 `postToMain` 取的是**执行那一刻**装着的派发器，
  于是上一个用例排下的延迟任务会落到下一个用例刚装的派发器上（落地线程 `HotSwap-Scheduler`）。
  因此 `processAnnotationsSkipsClassesWithoutOnReloadDescriptor` 的 `dispatches == 0` 断言在集成树全量跑时
  偶发为红。修法不依赖用例执行顺序、也不打 `@Order`/跳过：派发计数改为按线程分账（本测试线程 vs 外来线程），
  断言只认本线程同步派发，并新增一条确定性复现用例（排真实延迟任务 → 断言外来线程计数 ≥ 1、本线程恒 0）。


- **批次堆遍历：结果行里混进批容器数组自身（静默错配）**（`core/cpp/tool.cpp`）。根因是
  JNI 局部帧生命周期：`GetLoadedClasses` 枚举期的局部帧留到函数退出才弹，而 `GetObjectsWithTags`
  返回的 `jobject` 也是"当前帧"里的局部引用，帧一弹它们的 `JNIHandleBlock` 槽位立刻被随后
  `NewObjectArray` 的结果数组/行数组复用，填数组时写进行里的就成了容器数组自己（表现为行内
  自引用；旧实现用 `Object[]` 行数组，所以既不抛 `ArrayStoreException` 也不报错）。修法：枚举帧
  只覆盖枚举期、命中类转全局引用；行数组改为按 target 强类型，归属错配立刻抛
  `ArrayStoreException` 并**不吞异常**（打印现场 + 整体退回逐类路径）。
  另修：对象 tag 的槽位按"不同 target 掩码组合"计，组合数可超过 target 数，原实现按 target 数
  给容量会让槽位越界撞类 tag → 独立 `kMaxBatchSlots` 预算 + 溢出即退回逐类；实例收集分块上限
  收紧到 `BATCH_TARGET_LIMIT = 16`（检索 tag 数受控），存在性探测单独放开到
  `BATCH_LIVENESS_TARGET_LIMIT = 64`（不物化对象、不占对象 tag），因此 K=64 的布局门预探测
  仍是**一次**遍历。三条变异均被击杀：丢子类 → 多态等价用例红；批收集退化逐类 → 遍历次数断言红；
  恢复修复前的局部帧生命周期 → 探针 `[0]` 最小复现与大堆对照红（等价性用例抓不住，因为槽位未被
  复用时引用恰好还有效，这条只能由探针击杀）。

- **Gradle 插件的默认 JVM 参数新增一个常量 `-Dremold.agent.build_trigger_file=<buildDir>/remold/build-trigger`**
  （`buildTrigger = false` 时不注入，旧版本 agent 会忽略该未知参数）。这是默认参数的可见变化，特此点明；
  代理行为本身在无 marker 或旧 agent 下与之前一致。

- **`LibTool.getInstances` 移除 16 桶排序与退化点实测修正**（`core/cpp/tool.cpp` + 6 平台 native 库）：
  - **16 桶排序退化**：`5977cb1` 为缓解当时解释器慢路径引入的 16 桶排序在目标机（Linux aarch64 2M 实例，
    对比 `40de58a`）上让 `GetObjectsWithTags(16, ..., &tags_out)`（`collect` +320 ms）、原生分桶重排
    （`alloc` +20–40 ms）及 `fill`（+500 ms）合计退化约 +0.7–1.2 s；而同机微基准已证明 `ConstLoop`
    进 C2 后随机序与顺序差距上限仅 ≤ 42 ms。现回到单 tag（`allocateTag()` + `HeapObjectCallback`）与
    `GetObjectsWithTags(1, ..., nullptr)`。
  - **逐元素 `ExceptionCheck` 与 `PushLocalFrame(count + 16)` 退化**：在 `has_local_frame` 分支（前置
    `validateInstanceQueryClass` 已拦截基本类型与数组类）去掉了循环内 200 万次 `ExceptionCheck()`，改为
    循环结束检查一次；并将 `PushLocalFrame` 恢复为 `16`（本地 Windows x64 JBR 25 2M 实测：传入
    `2_000_016` 会导致 `fill` 从 120–140 ms 翻倍退化到 222–228 ms）。
  - **否决 `DisposeEnvironment()` 替代大查询清标**：本地 Windows x64 JBR 25 2M 5 轮对照实测显示，在
    `count > 32768` 时销毁 `jvmtiEnv` 虽避开清标 STW，但同步释放 2M `OopHandle` + 销毁/冷重建
    4M 槽 `JvmtiTagMapTable` 使第 2–5 轮 `cleanup` 维持在 600–638 ms、`iterate` 退化到 683–713 ms
    （稳态比复用常驻 `g_jvmti` + `clearTaggedClass` 的 259–297 ms / 575–622 ms 净慢约 500 ms），
    因此保留 `kTagClearWalkThreshold = 32768` 复用常驻标签表（Linux aarch64 待同口径复测）。
  - 回归：`LibToolTest.largeQueryClearsTagsAndRecoversForSubsequentQueries`（40,000 实例 `> 32768`
    连续两次枚举 + 后续 `hasLiveInstance`/`getInstances`/`getReferrers` 恢复校验）。

- **两阶段触发判据扩展到既有静态字段重写**：`InitFix.requiresReadThroughGuard` 现在除了
  "新增/类型变更字段"外，还会对**宿主的既有静态字段重写**（`@RemoldReinit` / 重放写任务）返回
  true——补丁写内存不会通知 JIT，单阶段下窗口期内重编译的读者可能一直读旧值，阶段 C 的第二次
  redefine 作为补丁后的 deopt 屏障。`ConstantValue` 编译期字面量常量（读者已内联字面量）除外；
  A 档 apply 重放写入的是另一个类型的字段，宿主阶段 C 覆盖不到，不纳入。
  单测：`TwoPhaseGuardTest` 新增"既有静态字段重写 → true / `ConstantValue` 常量重写 → false"；
  `BatchTwoPhaseStaticRewriteTest`（批次驱动 Stage A → patch → Stage C，1/1）与
  `DynamicTwoPhaseRedefineTest`（动态入口同顺序，3/3）验证两条路径。

- **跨类热更批次里前序类的权威 lambda 映射被静默丢弃**：`CellPropertyRef.afterRedefineBatch` 在整批类重定义
  完成后才逐类回调，但 `matchMethods` 读的是 `LambdaAligner.LAST_RESULT` 全局单槽——单槽此刻只剩
  "本批最后一个被对齐的类"，批内 A、B、C 三类时 A/B 与单槽类名必然不等，权威映射被跳过，只剩 0.6
  相似度兜底（同宿主多条同形 lambda 时可能配对到错误的 body）。修复：`LambdaAligner` 增加有界（LRU 128）
  且加锁的按类快照表 `lastResultFor(内部名)`，`align` 的入口清空、成功、失败三条路径统一发布；
  `matchMethods` 改为按类检索，仅当按类登记缺失且 `LAST_RESULT.alignedClass == 目标类` 时才走兼容回退。
  回归：`CellLambdaBatchAlignTest`（红→绿；变异：`lastResultFor` 退化为读 `LAST_RESULT`、或去掉消费者的按类检索
  → 用例红）。契约见 [`docs/lambda/03-publication-contract.md`](docs/lambda/03-publication-contract.md)。

- **`CellPropertyRef` 内部登记表的锁域不一致与回调强引用**：`chainCache`/`templateCache` 是普通 `HashMap`，
  读取方在 `synchronized (cellState)` 之外触碰，`clearAll` 却在 `cellState` 锁内清它们——两者没有互斥，
  锁只是看起来有效；`KNOWN_DEFAULTS` 是未同步的 `WeakHashMap` 视图（探测式清理会改内部表）；
  回调登记表对 callback 持强引用（callback 常捕获宿主类），元素不可达后整条对象图滞留到下一次热更。
  现改为并发容器 + 同步弱集合，回调登记改为 `WeakReference<Object>` 并在注册/注销/重建前清理死项。
  回归：`CellPropertyLifecycleTest`（清理语义 + GC 弱引用终局；变异：prune 漏判 callback、或给登记表加回强引用
  → 用例红）。

- **`UpdateRef` 漏判 `BootstrapMethodError` 形态的热更链接异常**：`isHotSwapLinkageError` 只判
  `IncompatibleClassChangeError || NoClassDefFoundError`。lambda 调用点把 `implMethod` 记在自举参数里，
  目标方法被删除/改签名后同一调用点再触发时 `LambdaMetafactory` 自举失败抛 `BootstrapMethodError`
  （直接继承 `LinkageError`，不是 `IncompatibleClassChangeError`），旧逻辑会把它重新抛穿，回调每帧刷屏崩溃。
  现只加宽这一类；原因链含 `ExceptionInInitializerError` 仍判业务异常，`VerifyError` 等照旧抛出。
  回归：`UpdateRefLinkageGateTest`（判定矩阵 + 包装回调终局 + `VerifyError` 同形对照；变异：revert 实现 → 用例红）。
  同批次修正 `eventsRun` 的 WrappedRef 分支注释：`EventCons` 实现 `WrappedRef`，按内容注销可用，
  旧注释"`unwrapTargetKey` 不解 `EventCons`"与实现不符（`eventsRunWrappedRefEntryCanBeRemovedByContent` 锁定）。

- **`getInstancesInternal` `!result` OOM 回退路径的悬空指针读取**：旧代码在 `!has_local_frame` 清理
  `instances[i]` 局部引用前先调用了 `jvmti->Deallocate(instances)`。现调整为先释放局部引用再
  `Deallocate`。

- **零捕获死分支错桥（S29 形态）**：`stepCaptureBridge` 在唯一候选是"零非接收者捕获"的目标时，
  仅凭 `hits == 1` 建桥。同宿主同 SAM 的兄弟候选若因无 `-g` 捕获类型歧义无法通过 `planBridge`
  映射，就会被漏计，旧实例被桥到 `n -> ""` 这类空捕获死分支。修复：零捕获唯一目标时统计
  `bridgeGatesHold` 可过的候选（含未过映射的兄弟），≥2 时必须走宿主序号消歧；消歧失败放弃建桥、
  保留旧方法体。回归：`S29ZeroCaptureBridgeTest`（红→绿，变异：关闭守卫 → 红）；S22/S24/S45/S47
  合法 0 捕获缩减保持绿。

- **同宿主多条同形 lambda 同时丢捕获时捕获桥被整体放弃（S45 形态）**：`stepCaptureBridge` 要求唯一目标
  （`hits != 1` 即拒绝）；当宿主里两条同形 lambda 同时丢掉捕获（如 `buildSwitch` 的两条
  `(I)String` → `()String`），`mappingByType` 在"新捕获为空"时对每个候选都返回空映射，两个候选都
  通过 `planBridge`，于是 `hits = 2`、整组静默放弃，旧实例停在 V1。现增加受限消歧：**只有同宿主
  新旧调用序列长度一致**（⇒ 没有插入/删除）时才按序号取对应目标；长度不一致（S40 的中间插入）仍拒绝
  位置配对。回归：`LambdaBridgeAlignTest.ambiguousCaptureBridgesDisambiguateByHostOrdinal`
  （两条旧键各接同序号目标，变异：关闭序号消歧 → 用例红）。

- **未加载新注入组被阶段 A 一致性校验误回滚（S37 形态）**：此前未加载的 `Host + Host$1` 在 V2 以
  `[INJECTED]` 按新字节码定义后，阶段 A 的宿主/匿名一致性判据仍要求它们出现在 `redefineClasses`
  的成功集合里；它们既不在 `definitions` 也不会有成功记录，于是整组被误判"半生效"，打出
  `[HOTSWAP-PARTIAL] Stage A ...` 与 `ROLLED-BACK-A`（并要求重启），而它们本来就已经按新字节码定义完毕。
  修复：`RemoldAgent` 记录本轮 `injectNewClass` 成功的新类集合，一致性判据
  `stageAConsistent` 对**新注入方**豁免（宿主注入视为成功；匿名类若也是新注入则不要求阶段 A 记录），
  混合组只豁免注入方、已加载方仍校验。回归：`StageAConsistencyTest`（全注入组不回滚 / 已加载组漏一个
  必须回滚 / 混合组只豁免注入方）；变异：去掉注入豁免 → 用例红。
  **真机验收（2026-11-13，JBR 21.0.9）**：用重建后的 agent jar 重跑客户端回归，`PASS=55 / KNOWN-GAP=8 /
  FAIL=0`；全日志无 `[HOTSWAP-PARTIAL]`、无 `ROLLED-BACK-A`；`S37` 与 `S37$1` 在 V2 直接 `[INJECTED]`
  成功，本轮 42 类重定义、跳过的 4 类仅为刻意触发 `LOCAL-CLASS-REJECT` 的 S19 用例；V3 轮 `[DIFF]` 正常命中
  两者，输出 `ret=lazy:v3:k|box=lbox:m-v3|fresh=lazy:v3:k`。

- **捕获桥在带形参的 SAM 上漏压尾部实参（JBR 21 真机崩溃）**：`LambdaAligner.injectBridgeBody`
  过去只按捕获表压值，`Function`/`Consumer`/`Stream` 这类 SAM 的尾部实参没有转发给目标。
  重定义路径不跑字节码校验器，旧 lambda 实例经桥调用时目标读到 `null` 或垃圾引用——探针实测
  `NullPointerException`、`IncompatibleClassChangeError`，真机为 native
  `EXCEPTION_ACCESS_VIOLATION`（崩溃点随实参用途落在 `LinkResolver::resolve_invoke` /
  `Klass::method_at_vtable` / `StringConcatHelper::stringOf`）。现按目标描述符反推尾部个数，
  从老槽位原样压栈，并逐个校验老/目标尾参类型；第二轮把解析出的 `sources` 截断到捕获表长度，
  避免桥退化成幽灵。回归：`LambdaBridgeAlignTest` 新增两个用例（含"定义对齐产物后按老描述符
  调用"的终局断言），`LambdaBridgeProbe` 新增三个现场形态场景（S01 多层 Stream 嵌套、
  S04 体内拓扑翻转、`Function` 基本形态）。

- **捕获桥跨宿主错配（S14 静默错值）**：`makeInstToStatic` 与 `makeStaticToInst` 交换 this
  形状时，两个"仅字面量不同"的外层 lambda 拿到同一个 `L:<模板哈希>` 宿主键，内层 Supplier
  被判成"同宿主"而跨宿主桥接——retained 实例跑另一宿主的新体（`s2i=noThis:y-v2`），不抛异常。
  现在 lambda 宿主键改为链式 `L:<hash>@<宿主链>`，`sameHost` 不再接受"哈希相同"当同宿主证据。
  回归：`LambdaBridgeAlignTest.thisShapeSwapAcrossHostsIsNotBridged`（断言无跨宿主 BRIDGE 事件）；
  变异：去掉宿主链 → 用例红。

- **保留体与新内层 lambda 混跑（S23 静默错值）**：外层 varargs lambda 被删、内层
  `AutoCloseable` lambda 被配对更新时，旧外层保留体调用到新内层体，输出既非 v1 也非 v2
  （`closed-v4-v3`）。`OrphanBodyRetention.handleReason` 现在拒绝"旧体 indy 句柄指向的本类
  合成 lambda 未进幽灵计划、却存在于新类"的保留，回退默认值桩并点名原因；判据刻意排除
  `access$`（访问器是直接调用目标，不是 lambda impl）。回归：
  `LambdaBridgeAlignTest.retainedBodyIsRefusedWhenItsNestedLambdaWasUpdated`；变异：关掉闸门 → 用例红。

- **枚举常量体被当匿名类静默移出批次（S22）**：批次的匿名类路由只按类名 `$\d+` 判定，把
  `Op$1`（`ACC_ENUM`、独立类）塞进"宿主 `Op` 的匿名组"；对齐器按字节拒绝该候选、不产出对齐
  字节，随后批次把未消费的匿名类移出本批——无日志、无跳过台账，`Op$1` 永远停在旧版本。
  修复：路由改用 `AnonClassAligner.isBatchAnonClass(className, bytes)`（名字只做前置筛选、准入
  以字节为准），枚举常量体按普通类直接重定义；未消费的匿名类移出时写 `ANON-NOT-ALIGNED`
  跳过台账并发 warn。回归：`EnumConstantBodyRoutingTest`（枚举体不得入组 / 真匿名类仍入组）；
  变异：路由退回名字-only → 用例红；`:tests:test` 全绿。

- **匿名类批次路由跨宿主误归属（S22 修复的回归）**：改字节准入时 `newAnon` 丢掉了宿主前缀，
  每个宿主的对齐周期都拿到**整批**的匿名类，第一个宿主把其他宿主的 `$N` 类一并移出
  `newBatchBytes` → 真机上 `$S17$1`、`AnonymousLambdaLab$1..5` 等被记到 `$S11_DeepNesting66$Wrap`
  或 `NestedLambdaLimitLab` 名下跳过，JUnit `V2 S17` 停在 `box:m-v1`。修复：
  `AnonClassAligner.groupBatchAnons` 按**类自身归属**一次性分组（一个类只归一个宿主），
  宿主循环只处理自己组内的 `newAnon`；`oldAnon` 同样按宿主相等过滤。回归：
  `EnumConstantBodyRoutingTest.sameBatchHostsDoNotStealEachOthersAnons`（变异：分组忽略宿主 → 红）。
  **真机验收（2026-11-13，JBR 21.0.9，与 S37 同轮）**：`PASS=55 / KNOWN-GAP=8 / FAIL=0`；此前 3 条 FAIL
  （V2 S01 / S17 / S23）全部转绿，V2 S17 匿名类不再被记到无关宿主名下。

- **孤儿保留体在内层 lambda 被更新时退回默认值桩（V2 S01 / V2 S23 回归）**：上一版把
  "嵌套 lambda 被原位更新"当成拒绝保留旧体的理由，外层嵌套孤儿因此退回 `default-value stub`
  返回 `null`（`ret=null`）。改为**旧实例语义优先**：仍保留旧体，混跑（旧外层 + 新内层）风险由
  `OrphanBodyRetention.updatedNestedLambda` 检出并发 `warn` 点名；彻底消除混跑需"连带保留子体"，
  登记为技术债（`docs/status.md` §4.2）。回归：
  `LambdaBridgeAlignTest.retainedBodyKeepsOldBodyEvenWhenNestedLambdaWasUpdated`。
  **真机验收（2026-11-13，JBR 21.0.9，与 S37 同轮）**：`PASS=55 / KNOWN-GAP=8 / FAIL=0`，V2 S01 / S23
  不再返回 `null`（保留旧体）。

## [0.3.0] - 2026-12-10

### Summary
目标捕获与处理顺序的独立验证（C6）、发行 agent JAR 的字节可复现性、以及 P0.5 探针的三态结果。
三项都是**验证能力**的改进，不改动产品字节语义。

### Added
- **C6：目标捕获与处理顺序验证（PROVEN）** —— 三个真实 host 在一次 `scheduleTargets(List)` 批量入队后，
  由**一次** `WORKER.execute(flushPendingTargets)` 处理；四场景（`A,B,Q` / `Q,B,A` / `B,A,Q` / `A,B,A,Q`）
  的声明顺序与实际处理顺序逐项一致，重复目标保留**首次出现位置**。变异 M1（`LinkedHashSet`→`HashSet`）
  与 M2（快照反序迭代）**均 KILLED**。**范围严格限定**为捕获列表去重保序与 flush 快照处理顺序：
  该轮 `transformer callback = 0`（目标字节未变 ⇒ no-op），**未**验证 JVMTI redefine 或真实重定义事件顺序。
  见 `docs/adversarial/42-mxin3-c6-flush-order.md`、
  `docs/adversarial/43-mxin3-ledger-review.md`。
- **发行 agent JAR 字节可复现** —— `:core:shadowJar` 显式钉住 `preserveFileTimestamps=false` 与
  `reproducibleFileOrder=true`，且 `writeStampIntoJar` 重写归档时给每个条目（含 stamp 条目）设置固定时间
  `1980-02-01T00:00` 并保留原压缩方式。此前漂移的真正写入者是该 `doLast` 重写（`new ZipEntry(name)` 既不设
  时间也不保留 method），不是归档任务的 mtime 默认值。**验证范围**：Gradle 9.7.1 + Temurin 25.0.5 +
  Linux-aarch64，同一受控环境三轮整包 SHA-256 一致（`7eb9745e…` ×3）且 605 个内容条目与修复前逐字节相同。
  **不宣称**跨 JDK / Gradle 版本的字节一致性。
  `docs/adversarial/45-agent-jar-repro.md`、`46-plugin-jar-repro.md`、`47-agent-jar-repro-fix.md`
- **P0.5 探针三态结果（载体层）** —— `:tests:twoPhaseProbe` 现在区分 `PASS=0 / FAIL=1 / INCONCLUSIVE=2`，
  优先级 `FAIL > INCONCLUSIVE > PASS`；JIT tier-4 前置未达时输出
  `INCONCLUSIVE reason=jit-tier4-not-reached`，附实际采样数、协议口径与运行环境，且**不执行也不宣称已执行**
  依赖 tier-4 的断言。**GitHub CI 的 Checks 结论层仍为红/绿二态**，三态目前只体现在日志与退出码上。
  `docs/adversarial/50-p05-tier4-inconclusive.md`
- **agent-jar-repro 针对性门禁** —— `ci.yml` 内新增可选执行 job（**不用 workflow-level `paths` filter**），
  构建输入变化时才真跑三轮重建，不相关 PR 记录 `NOT-IN-SCOPE`；`docs/adversarial/51-agent-jar-repro-ci.md`

### Changed
- 版本坐标统一为 `0.3.0`（`gradle.properties`、两个模板的 `remold.version`、README / README_EN /
  `gradle-plugin/README.md` 的插件版本示例与 fallback）。`v0.2.8` 与预发布 tag `v0.3.0-load-frontier`
  的历史身份不改写、不移动。

### Verification scope and known limitations
- **M7（跨进程会话身份）**：产品**不存在**该机制（`bootCount` 0 处、会话状态全为进程内静态、mixin 源零
  持久化/IPC、`session` 仅出现在 2 条告警字符串中）。状态为**需求待决**，不是"已通过"。
- **C7（拒绝后不推进快照）**：`NOT_CONSTRUCTED` —— 快照身份已定死为 `MixinHotSwap.LAST_RELOADED_BYTES`，
  但缺少真实活的 Mixin transformer / `Reloaded` 状态，**不能**包装成"宿主环境已验证"。
- **风险 41 整体仍 OPEN**：`live` 查找与 `Class` identity 可达性已证（子能力），但真实拒绝、`blockHost`、
  `BLOCKED` 生命周期、`GATE_REJECTED` 均无运行期证据。逐项边界：LaunchWrapper 匿名类同名异字节
  = 结构性不可行、具名类 = TERMINATED（R41H）、Fabric fork（`net.fabricmc:sponge-mixin:0.13.4+mixin.0.8.5`）
  = verdict **B**（命名仍用随机 UUID，仅改定义/映射路径）、ModLauncher = UNKNOWN（无 artifact，
  且本身不含 Mixin 生成器）。**风险 41 未关闭。**
- **X1 的 `[SKIP]` 早退路径仍 OPEN**：`P05Agent`/`LibTool` 不可用时载体仍 `exit 0`，与"探测跑了但前置未达"
  是不同语义，本轮未覆盖。X1 两条关键变异因 `battle_mutation` 对 `tests/**` 三通道全拒，为手工施加 +
  `battle_probe` 取证，属 **ACCEPTED_DEBT**，不等价于自动 mutation pipeline 通过。
- **Workflow Checks 尚无独立的 INCONCLUSIVE 结论**：`INCONCLUSIVE` 在 GitHub job 结论上仍表现为红。
- **`release.yml` 的可复现性发布阻断门尚未接入**（CI-BUILD-X03，发布前置条件）。

## [0.2.8] - 2026-11-12

### Summary

面向使用者的变化（细节见分类，不重复）：

- **更多"不兼容改动"在热更前被挡下**：注解默认值变化、Record 新增组件、方法与字段静态性翻转、
  删除构造器、枚举顺序/常量增删、删除仍有外部读者的成员，都会得到点名到成员的原因；不再出现
  "重定义成功、运行期才崩"。
- **lambda 相关三处静默错误被收口**：删除 lambda 后旧调用点不再拿到 `null/0`（非 void 保留上一轮
  返回值）；兜底配对不再静默错绑旧体（改为 WARN + 拒绝）；缺 `-g`（无 `LocalVariableTable`）时
  捕获 lambda 换序不可判定，现在明确告警并可用 strict 模式直接拒绝。
- **热更闪断窗口继续收窄**：新增字段/改字段类型导致的"并发线程先读到 0/null"窗口，现在也覆盖
  单类动态热更（Mixin 新增 `@Unique` 字段并在 `@Inject` 里立即读取的路径）。
- **签名漂移不再无声**：参数注解、泛型签名变化现在有成员级 `[SIG-DRIFT]` 告警点名。
- **日志可直接贴给老外/采集端**：运行期日志与用户可见提示全部英文，GBK 控制台不再乱码。
- **Gradle 插件更省心**：agent jar 自带版本号并对账替换过期本地 jar；新增 `cleanRemoldCache`。
- **本版构成**：0.2.8 是"安全门 + 稳定性"大版本，包含 v0.2.7 tag 之后合入的一整批兼容性门禁
  （注解默认值/Record/静态性/构造器/枚举/签名漂移/lambda 三类）与两条热更可靠性特性
  （孤儿 lambda 保留旧体、动态单类两阶段）。

### Added

- **动态单类热更接入两阶段（关闭 `redefineDynamic` 的读穿窗口）**：消费
  `InitFix.requiresTwoPhase`，在**调用内部同步**完成 阶段 A（新结构 + 旧方法体）→ 补存量实例 →
  阶段 C（现成的 `runtimeBytes`），返回时已是终态，公开返回语义不变，不重跑 transformer 桥接或
  `InitFix.transform`；阶段 C 失败按 VM 级/非 VM 级分流（VM 级毒化并停在阶段 A 提示重启；非 VM 级
  回滚基线并返回 `false`）；纯方法体热更仍单次重定义。
  验证：`DynamicTwoPhaseRedefineTest` 2/2（录制 `Instrumentation` 断言两次 redefine 的顺序与字节，
  变异 `twoPhase=false` 变红）；真机 JBR 21 DCEVM `redefineDynamicNoBaselineProbe` 13/0
  （日志 `two-phase: A -> patch -> C`，存量实例 `b=42`）。
- **孤儿 lambda 保留上一轮方法体（非 `void` 默认开启）**：幽灵桩不再返回类型默认值，而是保留上一轮
  方法体（帧与异常表一并搬运）；旧体引用本轮已删的本类成员或静态性翻转时回退默认值桩并输出英文原因。
  `void` 孤儿默认仍 no-op（`-Dremold.agent.orphan_retain_void=true` 可开）；首次真正调用输出一次
  点名 WARN，多轮热更原样搬运。规格 `docs/lambda/02-orphan-body-retention.md`；
  `OrphanBodyRetentionTest` 6/6（变异：关闭保留 → 3 红，关闭存活判据 → 1 红）。
- **Gradle 插件：agent 版本对账 + `cleanRemoldCache`**：`remold-agent.jar` manifest 写入
  `Remold-Version`，本地 jar 与配置版本不一致时重新解析并覆盖（日志点名被忽略的旧文件），版本匹配走
  离线快路径；显式 `agentJar` 只告警不覆盖。`cleanRemoldCache` 默认只清项目 `.gradle/remold` 与
  `build/remold`，共享缓存需 `--global`，刻意不挂 `clean`。单测 `RemoldAgentVersionTest`、
  `CleanRemoldCacheTaskTest`。
- **agent 自举打开 JDK 内部包**：`ModuleOpener` 在 `premain`/`agentmain` 第一行
  用 `Instrumentation.redefineModule` 把 9 个 JDK 内部包对所有 unnamed module 一次性 export + open，
  用户不再需要 `--add-exports`/`--add-opens`；补 `EVERYONE_MODULE` 兜底（覆盖 premain 后才创建的
  加载器）与插件初始化时再开一次（宿主加载器的 unnamed module premain 时还不存在）。

### Changed

- **枚举安全门收口**（顺序 + 常量集合 + 对齐器抢跑 + 拒绝诊断）：
  - 新增 `CHANGED_ENUM_ORDER` 与 switch 级联阻断：枚举声明顺序变化会让旧 `ordinal` 读者错位；
  - `ClassDiffUtil` 产出 `addedEnumConstants`/`removedEnumConstants`，布局门以
    `ENUM_CONSTANT_SET_CHANGED` 拒绝并提示重启，同批直接引用变更常量的调用方一并移出；
  - 拒绝原因改为实测阻断清单：JIT 编译后的旧常量表、`$SwitchMap$`/`$SWITCH_TABLE$` 补不出新 case、
    存量 `EnumMap`/`EnumSet` 无法扩容（JBR 21 真机 30 次独立 JVM、javac 21 与真 javac 8 两种字节码；
    `tests/enum-append-probe/`、`docs/runtime/04-enum-constant-append-infeasibility.md`、`D-ENUM-1`）；
  - `MixinMemberAlign` 不再把 `$VALUES` 等 JVM/javac 合成字段当 Mixin 成员而抢跑恢复基线顺序，
    枚举类不做字段表重排、被删常量不复活成墓碑字段。
- **注解默认值漂移 fail-closed**：注解成员默认值变化/移除/新增时默认拒绝——已加载的
  消费者类仍读旧默认值，热更无法回填；批量路径整轮共退、动态路径拒绝并点名，显式降级通道
  `-Dremold.agent.annotation_default_change=allow` 才放行且必须打 WARN。
  覆盖：`ClassDiffUtilTest` 10 条、`AnnotationDefaultGateTest` 6 条、`AnnotationDefaultProbe`。
- **lambda 兜底配对改 fail-closed**：旧 callsite 找不到确定归属时不再静默错绑到某个新 body，
  改为 WARN + 拒绝配对；补充门禁状态自报、永久护栏、大样本语料（N=37）与误报评估。
  覆盖：`LambdaAlignTortureTest`（错绑与幽灵场景）、`LambdaBridgeAlignTest`。
- **无 `-g` 捕获 lambda 的严格模式**：类缺少 `LocalVariableTable` 时捕获形参名不可得、
  换序判定失效，旧实例会静默沿用旧行为；现在 `align` 输出明确 WARN 并登记
  `missingLvtLambdas`，`-Dremold.agent.lambda_strict=true` 时抛
  `LambdaAlignmentStrictException`（`[HOTSWAP-REJECT]` + 回滚该类）。
  `LambdaLvtStrictGateTest` 6/6（变异：注释 strict 抛错分支 → 精准变红）。
- **参数注解/泛型签名漂移成员级告警**：参数注解值/类型/删除变化、字段与方法签名泛型变化
  输出 `[SIG-DRIFT]` 点名（含派生类驱逐范围扩展）；类级泛型签名仍为已知未覆盖边界。
  覆盖：`ParameterAnnotationDriftTest`、`:tests:metadataDriftWarnProbe`（挂在 `:tests:check`）。
- **静态性翻转/构造器删除/环境开关覆盖检测**：方法与字段 static↔instance 翻转按 ICCE 拦截
  （旧调用指令写入 `incompatibleAccess`，布局门拒绝）；删除构造器按批次外读者拦截；`-D` 环境开关
  覆盖检测纳入同一门禁。覆盖：`MemberStaticnessAndConstructorScanTest` 7/7、8/8（变异：
  注释静态性翻转判断 → 2 红）。
- **Record 组件与 `@RemoldReinit` 初值可行性门**：Record 新增组件（有存活实例）拒绝；
  `@RemoldReinit` 授权前先核验切片可提取性（Record 组件/构造器参数自赋值/无合法初值表达式 →
  `LAYOUT-REJECT`），避免授权放行后存量实例被静默清零。`RecordAndReinitExtractabilityGateTest` 5/5。
- **`@RemoldReinit` 用户契约收口**：`-Dremold.agent.force_reinit` 从死配置接成真实逃生口（默认 false）；
  新增 `[REINIT] @RemoldReinit trigger on <类>` 逐字段点名触发原因；新增继承作用域门
  （`INCLUDE_SUBCLASSES` + 已登记子类写同一继承字段时拒绝点名子类）；Javadoc 补齐"Does not do"
  清单与 `CONDITIONAL` 语义表；拒绝文案列出**全部**不可提取字段及出路。
- **删除成员的读者扫描不再被 JDK 无关引用误杀**：只跳过**可证明无关**的引用（构造器 owner 不等；
  platform 前缀 owner 对非 platform 成员且仅限字段/static/private），实例虚方法仍 fail-closed；
  拒绝日志点名前 3 个 reader 类。覆盖：`UnrelatedRefReaderScanTest` 9/9。
- **普通类字段误重排修复 + 两阶段门控优化**：修正非 Mixin 普通类被成员对齐器误重排的问题；
  两阶段触发判据只看真正会写的零值暴露字段。
- **运行期日志与用户可见字符串全部英文**：主源码 17 处中文文案（6 个文件）译为英文，新增
  `./gradlew :tests:verifyLogLanguage`（挂 `check`）扫描主源码字符串字面量；规则写入 `AGENTS.md` §3。
- **发版坐标自检大小写敏感**：`verifyReleaseCoordinates` 不再只断言 POM 存在（大小写不敏感文件系统
  会掩盖拼写错误），按字面量校验两套坐标的 `<groupId>/<artifactId>/<version>`；8 个模块与模板/文档
  统一回 GitHub 账号真实大小写 `com.github.I-hope1.Remold`。验证：mavenLocal 16/16 坐标可解析，
  两套模板 `help --offline` 均解析到 `gradle-plugin:v0.2.8`。

### Fixed

- **Linux aarch64 原生库缺失（`UnsatisfiedLinkError`）**：此前映射到 Android NDK 产物（bionic ABI），
  在 glibc 下必然装载失败；`NativeLibraryName` 现按平台/ABI 选择新增的 glibc 2.17
  `libtoolaarch64.so`（随仓库分发，CI 校验 ABI、不再现场编译），`NativeLibraryNameTest` 锁住矩阵
  （变异：映射改回 Android 产物 → 2 用例红）。
- **CI 原生构建噪声**：aarch64 不再在 CI 现场构建（zig 内部 libc++ 构建绕过 `-w`，产生数千条注解）；
  探针 `AddFieldReloadProbe` / `DoubleBraceProbe` 补 `@SuppressWarnings`（刻意调用 JDK removal API）。
- **测试夹具调试信息档位**：`:tests` 的 SemAssert 夹具 `debugLevel` 从收窄档位
  改回全量 `-g`（`source,lines,vars`），与用户工程 Gradle 默认一致；收窄会丢 `LocalVariableTable`，
  使 lambda 捕获身份不可判定。

### Docs

- **设计文档只留设计**：`docs/initfix/04-target-design.md` 移除"落地状态/路线图状态列"，路线图与残余
  边界统一收敛到 `docs/status.md` §4.1/§4.2 与风险 9；`@HotswapInit` 标注为"目标设计、未落地"。
- **新增专题**：`docs/runtime/04`（枚举追加不可运行期修复）、`docs/lambda/02`（孤儿 lambda
  保留旧体）、`docs/releases/v0.2.8.md`（本版发布说明）。
- **`AGENTS.md`**：新增日志语言强制规则、代码地图补孤儿 lambda 保留与两阶段动态入口、
  按需文档索引补 runtime/04 与 lambda/02。
- **文档去内部代号**：清理状态/拓扑/Mixin 文档中的战役代号、批次编号与证据流水号，改为机制直述
  （约 40 个 docs 提交，不改行为）。

### Verification

- `./gradlew check`：820 JUnit 用例 / 0 失败 / 0 skipped；`verifyLogLanguage`、`verifyDocStatusMarkers`、
  `:gradle-plugin:validatePlugins` 全绿。
- 真实 DCEVM（JBR 21.0.9）：`liveDcevmTest` 44/0；`redefineDynamicNoBaselineProbe` 13/0
  （含 `two-phase: A -> patch -> C` 与存量实例 `b=42`）。
- 发版门：`publishToMavenLocal` + `verifyReleaseCoordinates` 8 模块 × 2 坐标族全 true；
  mavenLocal scratch 消费者 16/16 坐标可解析；两套模板 `help --offline` 通过。

## [0.2.7] - 2026-11-11

### Added

- **新 Mixin 运行期登记字节通道**：`MixinClassByteSources`（已登记内存字节 → 全部 watch 目录最新磁盘字节 →
  上次批次源码缓存）+ `MixinNewMixinBytes`（在 `MixinConfig.prepare()` **之前**把 Mixin 与 `$N` 内部类字节
  灌进 `IClassBytecodeProvider` 覆盖层与 core `BytecodeSources`，并驱逐上游 `ClassInfo` 负缓存）；
  `MixinBytecodeOverlay.applyToConfigs()` 把每个 `MixinConfig` 启动期捕获的 `IMixinService` 也换成服务代理
  ——纯 IDEA 编译（只落 `out/production/classes`）的新 Mixin 不再需要双写输出目录或重启。
- **子包相对名支持**：`honkai.XxxMixin` / `client.hud.YyyMixin` 这类多层相对名可登记、可墓碑自愈。
- **配置先到 / 字节后到的待决接力**：`MixinConfigDiffer.pendingUnresolvedMixins` + `retryPending`，先保存
  `mixins.json` 只记待决，随后 `.class` 落地即自动完成登记与目标重织入（TTL + 重试上限，名字被删即放弃）。
- **`ReloadMixinInfo` 结构契约突破**：`MixinReloadPolicy` 对齐 `priority`（final 字段）与 `interfaces`
  比较基线并支持失败回滚；`MixinRetarget` 在 `reload` 前就地迁移 `targets` 元数据与四处索引（失败快照回滚）；
  `MixinHotSwap` 对 `re-entrant lock` 瞬态做有界退避重试；`ClassDiffUtil.mustRejectHierarchyChange`
  把「父类变更」与「接口增删」分开判决（仅后者在 JBR/DCEVM 放行）。

### Fixed

- **合成类成员 schema 变化一律拒绝（真机终局裁定）**：`[观测]` 真机两分支实测——`fieldTableChanged=true` 时
  即便 `live{raw=0 reachable=0}`（堆上 0 实例），JBR-21 DCEVM 的 `redefineClasses` 仍必现
  `newlyNull=230`（抹掉 230 个具名 Record `LootCondition` 引用）。故删除「变化 + 无存活实例 → 放行」
  分支：只要字段表（含 `isStatic`/`isSynthetic`）相对已加载版本变化，一律 `gateRejected=1` +
  `BytecodeTransformerBridge.Abort` 宿主原子共退；`live{raw,reachable}` 保留为诊断读数。
- **禁止同批自动重试**：新增 `SyntheticAbortLedger`（宿主 → 被拒候选签名），`flushPendingTargets` 在
  `redefineDynamic` 之前按候选字节签名跳过同一份候选；候选字节变化（重编译）才清 `BLOCKED` 重新评估，
  成功落地即清账。修掉真机情况 1 的漏洞（同轮重试读到不同堆读数后放行 → 崩服）。
- **字段标志位纳入 schema 比较**：`MixinSyntheticSchema.loadedFieldSignatures` / `nodeFieldSignatures`
  把 `isStatic` / `isSynthetic` 一并比较，防同名同描述符但 static 翻转漏检（与 `AnonClassAligner` Tier 4
  门同口径）。
- **合成类存量实例（liveness）三档闸门**：真机 P0 复跑证明「字段表只增不减」不足以避开 JBR
  `ModifyInstances`——`fieldTableChanged=1` 的原地 redefine 仍把无关类 `LootContextPredicate`
  的 `combinedCondition` 冲成 `null`（230/244）。补上缺失维度：`MixinInnerClassHotSwap.syntheticLive`
  在每次合成类重定义前数堆上存量实例（`raw` = `LibTool.getInstances` 堆遍历，含不可达但未被 GC
  物理回收的临时实例；字段表变化且 `raw>0` 时一次 `System.gc()` 后再取 `reachable`），并打点
  `live{raw=… reachable=…} fieldTableChanged=… loaded=[…] fresh=[…]`。闸门分三档：字段表未变
  → 一律放行；字段表变化 + 有存活实例 → 拒绝并 `blockHost`（旧实例必成半残 0/null 且迁移污染无关堆）；
  字段表变化 + 无存活实例 → 放行（真机待裁定）；探针不可用 → 拒绝（fail-closed）。
  验证：`MixinSyntheticLivenessTest` 4/4（含产品探针真堆对照：强引用 `reachable≥1`、丢引用 + GC 后
  `reachable==0`）；变异 3/3 击杀（反转 liveness 判据 / 去掉宿主 Abort / 关掉整条闸门）。
- **合成类基线读取源（假接线 ①）**：`MixinInnerClassHotSwap` 的 `retainConstructors` 原先读
  `GENERATED`（本进程生成过的覆盖层）当基线，而 R0 启动期加载的合成类在 R1 首次热更时该覆盖层为空，
  于是旧 `<init>` 一个都保留不下来，闸 2 反而把这次重定义拒掉（真机 `executed=0, gateRejected=1`，
  随后 `NoSuchMethodError: <Target>$Anonymous$<hash>.<init>` 崩服）。改为 `baselineBytesForLoaded`：
  本加载器已生效字节 → premain 录口 `(loader 身份, 点分名)` → 最后才退回覆盖层；该读取不计 `missed`
  （分母口径是"闸 4 一次拒绝计一次"）。
- **宿主事务原子中止（假接线 ②）**：`BLOCKED` 原先只打日志——`reweave` 仍把已织入新 `<init>` 调用点的
  字节返回给 `redefineDynamic`，宿主照样被重定义成半残状态。新增 `BytecodeTransformerBridge.Abort`
  作为「本轮放弃本类重定义」的唯一信号：`applyTransformerBridges` 原样上抛、`redefineDynamic` 捕获后
  **不调** `redefineClasses`、批量入口把该类移出本批；`MixinReWeaver` 在入口与织入后各拦一次；
  `MixinHotSwap.flushPendingTargets` 每轮清理/重试并给出「宿主保持旧字节」的专属日志（不再误引向
  LayoutGate）。顺带修正 `BLOCKED` 的键：`apply()` 路径原先用 Mixin 模板名，现取
  `InnerClassInfo.getTargetName()`。
  验证：`MixinHotSwapWiringTest` 2/0 + `BridgeAbortTransactionTest` 2/0；变异 3/3 击杀
  （基线读回覆盖层 / 关掉 `BLOCKED` 拦截 / 吞掉 Abort 照常重定义）。

- **合成匿名类重建/重定义顺序**：`MixinInnerClassHotSwap.refeedForTarget` 不再「已回灌就跳过」，
  每次都按**当前** Mixin 模板重新生成合成内部类字节；若已加载类的字节或成员 schema 与新生成为不一致，
  在**目标类 redefine 之前**就地重定义（`redefineDynamic` 的桥接阶段在 `redefineClasses` 之前），
  关闭「目标已换新 `<init>` 描述符、合成匿名类还是旧构造器」的窗口（真机 `NoSuchMethodError:
  <Target>$Anonymous$<hash>.<init>(...)`）。
- **合成类 schema 变更放行**：`apply` 的成员 schema 门在 JBR/DCEVM 上放行（构造器描述符随
  Mixin→Target 映射变化是结构热更的正常形态）；标准 HotSpot 保持 fail-closed 拒绝并点名。
- **内部类新字节优先**：`registerInnerClassBytes` 优先使用本轮覆盖层里显式登记的新字节，
  不再被磁盘/源码缓存里的旧版本覆盖（真机复现：改了匿名类体却仍是旧 schema）。
- **生成方法墓碑桩保留（参考 `LambdaAligner` 的孤儿方法策略）**：`MixinMemberAlign` 在把生成成员名/顺序
  对齐回基线后，对「基线存在、重织入产物已消失」的 Mixin 生成方法（`handler$*`/`redirect$*`/
  `wrapOperation$*`/`modify$*`/`localvar$*`/`args$*`/`md$*`）补最小合法空操作桩（void→`RETURN`；
  返回类型与某入参相同→原样返回该入参；其余→零值），保持同名/同描述符/同访问标志/同方法表位置。
  JBR/DCEVM 在 safepoint 重定义后，**已在调用栈上的旧栈帧**继续执行旧字节码并调用旧 `handler$*`，
  墓碑桩让其无害返回，物理根除 `NoSuchMethodError: handler$*`（retarget 卸载旧目标时高发）。
  业务方法不复活（只处理合成成员）。
- **基线字段墓碑保留（Tombstone Field Retention）**：`MixinMemberAlign` 对「基线存在、重织入产物已消失」
  的字段保留同名/同描述符/同访问标志与基线槽位。Mixin `@Unique` 字段在 `retarget` 移走时不再从目标类
  字段表消失、迁回时也不再当新字段加回，**实例内存布局 R1~R4 全程恒定**，消除 JBR/DCEVM 的
  `ModifyInstances` 缩容/扩容与重复 `Applying instance field init patch`（真机 `LootContextPredicate.combinedCondition`
  被置 null 的肇事窗口）。
- **合成匿名类字段 Schema 锚定（禁止字段缩容）**：`plugin-mixin` `MixinSyntheticSchema` 以**已加载**合成类的
  字段表为锚，重生成产物缺哪个捕获字段就按原槽位补同名/同描述符墓碑字段（`ACC_SYNTHETIC`，无读者）；
  类型漂移（同名不同描述符）fail-closed 拒绝重定义。字段表恒等 → JBR/DCEVM 只做方法体替换
  （`ModifyMethodBodies`），**不触发 `ModifyInstances` 全堆重排**（真机 `combinedCondition` 被冲 null 的根因）。
  `MixinInnerClassHotSwap` 两条重定义路径（目标类前预重定义 / 兜底重定义）都接入该守门，并新增
  `[HEAPWATCH] before-synthetic-redefine` / `after-synthetic-redefine` 切面。
- **合成匿名类单调并集（同名异型字段重命名追加 + `<init>` 重载墓碑 + 事务一致性）**：
  `MixinSyntheticSchema.renameCollisions` 对同名异型的捕获字段按 `name$remold$<descHash>` 确定性重命名并
  改写类内 `GETFIELD/PUTFIELD`（基线槽位原封不动、新字段追加）；`retainConstructors` 从 `LOADED` 旧字节
  复制基线 `<init>`，新旧构造器重载并存；`MixinReWeaver` 在合成类无法安全落地时**中止宿主目标重定义**
  （规则 3，不产生"被调方拒绝、宿主已重定义"的分裂状态）。字段表因此只增不减、且永不缩容/漂移。
- **重定义三切面堆实例哨兵**：`remold.ref.HeapFieldWatch`（`-Dremold.probe.heapwatch=true`，
  `-Dremold.probe.heapwatch.class=...`、`-Dremold.probe.heapwatch.field=...`）在 `redefineClasses` 前、
  返回后、字段初始化补丁完成后枚举目标类实例并报告 `nullCount` 与首例身份；只读、默认关闭。
- **合成匿名类无实质变更短路（参考 `AnonClassAligner` 的 no-op 语义）**：`MixinInnerClassHotSwap` 记账
  已成功重定义的合成类字节，重新生成的字节与运行期已加载字节完全一致时跳过 `redefineClasses`
  （预重定义与兜底重定义两条路径都短路），避免 JBR/DCEVM 无谓的堆实例重写窗口。
- **`ClassInfo.cache` 锚回**：`MixinClassInfoRegistry.reassert` 在每次登记/重载成功后把
  `MixinInfo.getClassInfo()` 写回缓存，修复 `priority → interfaces → targets A→B→A` 往返后
  `MixinTargetContext.transformSingleDescriptor` 跳过 Mixin→Target 重映射、匿名内部类 `this$0`
  构造器签名停留在 Mixin 类上导致的 `NoSuchMethodError: <init>(SomeMixin, Target)`。

### Verification

- 单测：`MixinClassByteSourcesTest` 7、`MixinConfigDiffLoadTest` 2、`MixinNewMixinBytesTest` 3、
  `NewMixinRegistrarTest` 8、`MixinConfigDifferTest` 4、`MixinReloadPolicyTest` 8、`MixinRetargetTest` 5、
  `MixinConfigDifferPendingTest` 4、`ClassDiffHierarchyTest` 5、`MixinClassInfoRegistryTest` 4。
- 变异：新 Mixin 字节通道 7/7 + revert killed；priority/targets/interfaces 3/3 killed；待决接力 3/3 killed；
  ClassInfo 锚定 1/1 killed。
- 真机（Fabric dedicated server + JBR 21.0.9 DCEVM，agent/plugin 由本版本构建）：B3（`.class` 只在监控目录）+
  B5（子包相对名）登记成功；`priority` 1000→1500 生效；`implements` 标记接口在目标实例生效；
  `targets [A]→[B]→[A]` 双向迁移成功；含匿名内部类的 Mixin 在整条往返序列后不再抛 `NoSuchMethodError`。
- 真机（同构建，注入体内含匿名类 + 两条并发锤线程）：`priority → implements → targets A→B→A` 全往返期间
  持续调用注入方法，`hammer-failure=null` / `window-failure=null` / `anon-ctor-roundtrip ok=true` → `RESULT PASS`。
- 真机连续 4 轮（同一 JVM 不重启）：每轮 `priority → implements → targets A→B→A` 全程并发锤击，4/4 轮
  `hammer-failure=null` / `window-failure=null` / `anon-ctor-roundtrip ok=true`，每轮日志均出现
  `[MIXIN-ALIGN] retained N tombstone stub(s)`；0 次 `NoSuchMethodError`、0 次 `combinedCondition` NPE。

### Docs

- **Mixin 热更子系统专题文档体系**：新增 `docs/mixin/01..08`（不变量与类加载器权威、准入与覆盖层、
  重织入与成员对齐、结构契约突破、合成类单出口闸门与事务共退、端到端走查、运行期与诊断、决策与实证台账），
  并把原先零散的 `aligner-convergence-verification.md` / `synthetic-redefine-observability.md` 并入；
  `docs/topology/04/07/08` 同步增补 Tier 3.5 / Tier 4.5 / `findHoldingFields` 与"实例数不参与判决"的真机结论。
- **v0.2.7 封版**：真机同一会话 A1~A5（拒绝，`fieldTableChanged`/`gateRejected` 每轮 +1、`newlyNull=0`）
  与 B1~B5（自愈放行，`executed` 1→5、25 切面 `newlyNull=0`、双通道 `agree=6100/conflict=0`）全项达标。

### Known boundaries

- 接口**移除**无本地实证：只在 JBR/DCEVM 上放行并 warn，`ClassInfo` 接口表只增不删。
- Forge/NeoForge 无 `IClassBytecodeProvider` 覆盖层：带 `$N` 内部类的新 Mixin 仍可能需要一次重启。
- Mixin 升级导致上游内部字段改名时自动退化为「需重启」的 fail-closed 诊断。
- 合成内部类的成员 schema 变更在**标准 HotSpot** 上仍无法 redefine（JVM 限制），只能重启；JBR/DCEVM 上依赖增强重定义。

## [0.2.6] - 2026-11-09

### Added
- **L1 存量初值重放第一版（匿名类 `{{ ... }}` 双括号 / double-brace 初值写继承字段，默认关闭）**：`new XXX() {{ health = 250; }}`
  这类双括号初始化块改值时，存量匿名类实例按新**常量**初值重放。显式开启
  `-Dremold.agent.init_drift.parents=<父类名,...>`（白名单，空 = 关闭），且只处理
  非 final 基本类型、旧/新初值均为编译期常量、`PUTFIELD` owner 为匿名类自身的形态。
  写入走新增的 `HotswapBridge.KIND_CONDITIONAL_EXPECTED`：仅当实例当前值仍等于**旧初值**时
  才写，运行期改过的值（例如已受损单位的血量）不会被覆盖；实例集合按匿名类自身枚举，
  不会像父类 `@RemoldReinit` 那样批量重置所有子类实例；不写 `FieldLedger`、不改变
  `patchGenerated` 语义，重放成功的字段不再产生误导性的 `[INIT-DRIFT]` 告警。
  验收：`InitializerReplayTest` 11/0、`DoubleBraceProbe` 104/0（含条件跳过/非白名单/
  非恒定旧值/引用类型负向）、全量 JUnit 480/0 skipped；变异检查（白名单恒真、
  expected-CAS 改 FORCE）均按预期变红。设计见 `docs/initfix/12-L1-existing-initializer-replay.md`。
- **A 档 Kotlin `apply {}` 静态持有者初值重放（默认关闭）**：`object Blocks { val duo = Turret("duo").apply { health = 250 } }`
  这类 `object` / 顶层 `val` 持有者的内联 `apply` 写 Java `public` 字段，改常量时存量对象按新常量重放。
  显式开启 `-Dremold.agent.init_drift.apply_holders=<持有者类 fqcn,...>`（空 = 关闭）。分析只接受
  持有者 `<clinit>` 的直线形态：`NEW T; ...; ALOAD; <编译期常量>; PUTFIELD T.field; ...; ALOAD; PUTSTATIC holder.dest`，
  用局部变量副本溯源证明 `PUTFIELD` 的接收者来自唯一 `NEW` 站点、对象只存入唯一静态字段 `dest`（无其它逃逸）。
  写入协议：重定义生效后用 `GETSTATIC holder.dest` 取回那一个存量对象，再以新增的
  `KIND_CONDITIONAL_EXPECTED` 按旧初值条件 CAS 写目标类型 `T` 的字段——运行期改过的值跳过，
  `dest` 为 null/类型不符 warn 跳过，目标字段必须基本类型/非 final/非 synthetic/非 `@RemoldReinit`。
  不写 `FieldLedger`、不改变 `patchGenerated` 语义，独立报告 `PatchReport.applyReplayFields` 与
  `[INIT-APPLY-REPLAY]` 日志。Kotlin `var` setter（`invokevirtual`）、具名类属性（`<init>`，B 档）、
  方法体/局部（C 档）、引用类型字段不在范围。设计见 `docs/initfix/13-kotlin-apply-replay.md`。
- `api`: structured batch report — immutable `HotswapBatchReport` (batch elapsed time, the classes
  redefined in the batch, per-Mixin member deltas, InitFix patch scale) plus
  `HotswapBatchListener.afterInternalBatchReport()`. It is published alongside the existing
  `afterInternalBatch(List)` as a `default` method, so already-compiled listeners need no change.
  A `MixinChange` whose delta cannot be proven says so (`deltaKnown=false`) and the caller must not
  read its `0` as "nothing added"; `InitFixStats` only counts patches that actually completed.
  The data is collected per batch by the new `core` `BatchReportScope` and published only when the
  batch produced observable activity. `api` also gains `HotswapPlugin.isHostReady()` (default
  `true`) so a host can defer batches until it is ready.
- `minecraft-fabric-template`: client-side **HotSwap result toast** (`com.example.client.*`) shown
  after each hot-swap batch. It renders through 1.21.1's `Toast.draw(DrawContext, ToastManager, long)`
  (1.21.1 has no `Toast.update`), reads the structured batch report when the agent provides it
  (elapsed time / Mixin member deltas / InitFix stats), and degrades to an explicit "legacy agent"
  card on the published 0.2.5 agent instead of fabricating zeros. `HotSwapToastModelTest` covers the
  model formatting rules (unknown values, delta-known=false, three-line cap).
- Real Fabric 1.21.1 KnotServer anonymous-class probe extension
  (`tests/fabric-mixin-probe/anon/`): new S4 (long-lived field holder), S5 (`@Unique private` access),
  S6 (1→2 same-shape renumbering) and S7 (field-initializer constructor visibility) stages, an
  `ANON_EXPECT` mode and a de-trigger control per stage, each with its own evidence file. Recorded
  readings: S0~S7 all green, `EXT_GREEN=1`, exit 0
  (`anon/evidence/anon-ext-green.txt`, `anon-f2e2-all-green.txt`, `anon-final-all-green.md.txt`).

### Changed
- `plugin-mixin`: apply **Mixin config file diffs** at runtime. When a watched `*.mixins.json`
  loses (or re-adds) a mixin name, `onAssetsChanged` → `MixinConfigDiff` removes/registers the
  corresponding `MixinInfo` from the live `MixinConfig` and re-weaves the affected target classes,
  so deleting a mixin from the config drops its injected handler without a restart. Verified on a
  real Fabric 1.21.1 KnotServer: after removal the target class no longer has the handler method
  and the hook stops; a later class-file rewrite of the removed mixin is ignored instead of
  silently re-registering it; re-adding the name restores it (a re-add whose asset event was missed
  is re-checked on the next class rewrite, because the removed entry keeps its config path). Evidence:
  `tests/fabric-mixin-probe/evidence/newmixin-runtime-20261108.txt`. Client and non-Fabric
  loaders remain unverified.
- `plugin-mixin`: experimental runtime registration for a **brand-new Mixin class** that was
  not in the startup config's `mixins` list. When `IMixinTransformer.reload` returns no targets,
  `NewMixinRegistrar` reflectively appends the class to the owning `MixinConfig`, runs
  `prepare` + `MixinInfo.validate()`, then re-weaves the declared targets through the existing
  `redefineDynamic` path; validation failure rolls the registration back and tells the user to
  restart. On Fabric, an already-loaded target is handled by temporarily spoofing
  `FabricLauncher.isClassLoaded(target)` during `MixinConfig.prepare` (the narrow window in which
  `MixinInfo` rejects loaded targets), then restoring the launcher and re-weaving the target via
  `redefineDynamic`. Non-Fabric loaders and mismatched Mixin internals fall back to the explicit
  restart hint. Unit coverage: `NewMixinRegistrarTest` 6/6 (package match, idempotent
  registration, full rollback, missing-processor degradation, Mixin internals contract).
  Real Fabric 1.21.1 KnotServer E2E: an unloaded target picked up the new Mixin on first load
  (hook count 1, return value preserved); an already-loaded target was registered, re-woven and
  redefined, and its hook fired (hook count 1, return value preserved). Evidence:
  `tests/fabric-mixin-probe/evidence/newmixin-runtime-20261108.txt`.

- `minecraft-fabric-template`: the template baseline moves back from 1.21.4 to Minecraft **1.21.1**
  (yarn 1.21.1+build.3, loader 0.16.9, fabric-api 0.105.0+1.21.1); 1.21.4 had no compatibility
  advantage for 1.21.1 mod authors. The `ActionResult` / `Item.Settings.registryKey` migrations and
  the 1.21.4 item-definition assets are gone with it.
- The Fabric **client gametest** (`fabric-client-gametest-api-v1`, available from 1.21.4 only) is
  preserved as the standalone probe `tests/fabric-gametest-1.21.4/` instead of pinning the template
  to 1.21.4. It keeps the real-client assertions (item registration, hotbar model screenshot, real
  right-click chat message) and its own Gradle build; the Toast client package is removed there.

### Fixed
- **读穿 NPE（`redefineClasses` 返回后、`InitFix` 补丁完成前，新增字段仍是 `null`/`0`）**：内部批次路径
  （文件监听 → `processChanges`）改为两阶段 Schema-First 重定义。当本批确实要补「新增/类型变更字段」时，
  先提交**阶段 A**（新结构 + 旧方法体，构造器/`<clinit>` 保留新体），随后对存量实例执行 InitFix 补丁，
  最后提交**阶段 C** 的新方法体；窗口内的旧方法体在编译期不认识新增字段，读线程不会 NPE，阶段 A→C 之间
  新建的实例由新构造器直接初始化。纯方法体热更不触发两阶段（零额外 redefine）。默认开启，
  `-Dremold.agent.two_phase=false` 可回到旧行为；外部 IDE/JDWP 重定义与 `redefineDynamic` 通道仍未接线
  （见 `docs/status.md` 风险 9）。验收：`TwoPhaseProbe` 72/0（真实 `processChanges` + 50k 实例 + 并发读线程：
  关两阶段稳定 NPE、开两阶段零 NPE）、`TwoPhaseGuardTest` 5/0、全量 JUnit 527/0 skipped。
- `core` `remold.reflect.mixin`: extracted the Mixin config-diff / new-Mixin registration logic into a
  loader-neutral, reflection-only engine (`MixinConfigDiffer`, `NewMixinRegistrar`, `MixinConfigContext`).
  No Mixin/ModLauncher compile-time dependency in core; `plugin-mixin` (Fabric) and
  `plugin-forge` (Forge/NeoForge) are thin adapters.
- Mixin hot-swap no longer dies with `NoClassDefFoundError: LoadedTargetSuppressor`: the "target already
  loaded" suppressor now crosses the core boundary as plain JDK functions (`Function`/`Consumer`) instead of
  a core interface implemented by plugin classes, so a plugin/core version skew degrades to a diagnosable
  "suppression unavailable" path instead of a linkage error that kills both the success and failure branch.
- Anonymous-class alignment no longer orphans an edit just because a sibling anonymous class shares its shape: a body-structure similarity tier (anonymous-class references masked, literals excluded, strict margin, both-way unique) decides the R2b case, and only after that fails does an approved liveness fallback pair a whole ambiguity group whose old candidates all have zero live instances (logged as `deterministic-dead-pair (0 live instances)`). The orphan warning now names the old classes with their live-instance counts, the holder fields, and the `@RemoldReinit` escape hatch.
- A field whose initializer allocates a Mixin-generated anonymous class is now initialized on hot reload: the plugin pre-generates the synthetic inner classes of a freshly woven target (before InitFix's metadata scan) and feeds them into `BytecodeSources`, so `InitFix` can decide the constructor's protected status instead of refusing the patch. `loadCounter` is restored afterwards so the class is still treated as not-yet-loaded for the real defineClass.
- The orphan warning now names the real holder fields: proven by the assignment flow (`NEW <anon> -> <init> -> PUTFIELD`), or listed as candidates when the field is declared as the anonymous class's supertype/interface (a `Supplier` field holding a `Supplier` anonymous class used to be reported as "no host field holds them").
- A start-up readiness gate (`api` `HotswapPlugin.isHostReady()`, default `true`;
  `core` `StartupGate`, `-Dremold.agent.ready_timeout_ms`, default `0` = never release on time)
  defers batches until the host says it is ready, and `core` `BatchWatchdog` dumps all thread
  stacks **once per batch** with `[HOTSWAP-STALL]` when a batch exceeds
  `-Dremold.agent.batch_stall_ms` (default `15000`, floor `5000`). The watchdog now covers the
  debounce Class batch, the manual `triggerHotswap()` entry and `retransformLoaded`, through an
  `enter`/`exit` scoped API that allows at most one armed watchdog per batch.
- Weaving-generated synthetic classes can now feed their bytes into `remold.BytecodeSources`, so Nest scanning and `InitFix`'s constructor-visibility check can resolve them instead of failing closed with an unattributed warning.
- Mixin hot-swap now covers Mixin inner classes: a newly introduced anonymous class inside an `@Inject`
  handler no longer fails with `ClassNotFoundException` + `innerClass is null`, and editing only an
  already-loaded anonymous class body now redefines the generated `Target$Anonymous$<uuid>` class instead
  of ending in a silent `[DYNAMIC-REDEFINE] no-op`. `MixinBytecodeOverlay` installs an `IMixinService`
  proxy that serves bytes only for explicitly registered internal names (everything else falls through to
  the host provider) and evicts the upstream negative `ClassInfo` cache entries; `MixinInnerClassSupport`
  holds the attribution / nested-name pure functions; `MixinInnerClassHotSwap` regenerates the synthetic
  inner class by `InnerClassGenerator`'s stable unique name and redefines it (member-schema changes are
  rejected with a directed diagnostic instead of going around the layout gate); `handleInnerClassChange`
  routes an `Outer$N`-only edit back through the outer Mixin.
- Forge/NeoForge: `ModLauncherClassTrackerSpoof` temporarily removes target names from
  `ModLauncherClassTracker.loadedClasses` inside the `prepare()` window, restores them in `finally`, and
  fails closed when the tracker shape is unknown; `ForgeMixinConfigDiff` wires `onAssetsChanged` to the
  shared engine and `ForgeMixinHotSwap.scheduleTargets` re-weaves the affected targets.
- Real E2E: Forge 1.21.1 and NeoForge 21.1 dedicated servers now remove a Mixin name from
  `*.mixins.json` (hook stops), re-add it together with a brand-new Mixin (both hooks fire); evidence
  `tests/fabric-mixin-probe/forge-classinfo/evidence/forge-1.21.1-configdiff-after-fix.txt` and
  `tests/neoforge-mixin-probe/evidence/neoforge-21.1-configdiff-after-fix.txt`.
- `RemoldAgent`: split the single file debounce into two independent trailing-edge streams.
  Every `.class`/`.jar` event resets the **Class** quiet window (default lowered to **800 ms**);
  resource/config events use their own **250 ms** window and never postpone a Class batch.
  A pure `DebounceWindow` state machine (tested without sleeping) decides which stream is due;
  the scheduler only drains the due stream, and the manual `triggerHotswap()` entry still cancels
  the pending timer, clears both deadlines and force-drains all queues. Gradle DSL gained
  `assetShakeMs`; `README`/`README_EN` defaults updated.
- Gradle plugin: the Remold agent JVM arguments were injected only into the loader `client` run
  container, so `./gradlew runServer` (Fabric Loom / ForgeGradle / NeoForge ModDevGradle) started
  without `-javaagent`, and Fabric gametest runs (`clientGameTest` / `gameTest`) also missed it.
  Client, dedicated-server and gametest runs now receive the same arguments; auto-deploy also
  wires `runServer`, and the IDEA Loom sync covers `Minecraft_Server.xml` as well as
  `Minecraft_Client.xml` (Application-style `VM_PARAMETERS` and Gradle-style `vmOptions`).
- Release tooling: the Gradle plugin's JitPack publication published the bare version (`0.2.5`),
  while the packaged `remold.gradle(.kts)` shims and both project templates request
  `com.github.I-hope1.Remold:gradle-plugin:v<version>` - so offline / `mavenLocal` resolution of the
  plugin dangled. The publication now uses the `v`-prefixed version like every other module;
  `panama` gained the JitPack publication it was missing; and all consumer coordinates were
  canonicalized to the real repository account casing (`com.github.I-hope1.Remold`), which also
  removes a Gradle module-metadata group-case mismatch that only appears when a `.module` file is
  present.
- New `verifyReleaseCoordinates` task (`./gradlew publishToMavenLocal verifyReleaseCoordinates`):
  asserts that every publishable module has both coordinate families
  (`io.github.i-hope1.remold:*:<ver>` and `com.github.I-hope1.Remold:*:v<ver>`) under
  `~/.m2/repository`, so a missing/mismatched publication fails the release instead of silently
  dangling in the templates.

### Notes
- Release-window verification: `./gradlew check` → BUILD SUCCESSFUL, **JUnit 597 tests,
  0 skipped, 0 failures**, including `verifyTestCount` and `verifyDocStatusMarkers`. The per-feature
  bullets above quote the full-suite snapshot recorded when each feature landed (480 → 527); 597 is
  the release-window figure and is not mixed with those snapshots.
- The evidence harness itself has known false-PASS / false-kill modes (exit code 127 recorded as
  "killed", cmd banner-only output recorded as PASS, Gradle `UP-TO-DATE` duplicate stdout hashes
  treated as new evidence). Every "PASS"/"killed" claim in this release presumes human review of the
  raw log; the tool-side fixes are tracked in `docs/status.md` §0.10.

## [0.2.5] - 2026-11-07

### Added
- Forge/NeoForge: newly declared `@Mixin` members (an `@Inject` handler method, a `@Unique` field)
  now hot-swap instead of demanding a restart. `plugin-forge` adds them to the `ClassInfo` that
  `MixinInfo.reloadMixin` reuses **before** `IMixinTransformer.reload` and rolls them back when the
  reload is rejected; every member lookup is resolved against the host ClassLoader's own
  `FieldNode`/`MethodNode` types, so a stale agent-side ASM copy cannot be matched.
- `core` `remold.reflect.ClassInfoMemberSync`: one shared member-sync engine. `plugin-mixin`
  (Fabric) and `plugin-forge` (Forge/NeoForge) are now thin adapters (type erasure + log prefix);
  the engine builds its rollback handle before mutating the member sets, so a half-way failure rolls
  back on **both** sides.
- Real-container E2E probes for the above: `tests/fabric-mixin-probe/forge-classinfo/` (Forge
  1.21.1) and `tests/neoforge-mixin-probe/` (NeoForge 21.1, Mixin config registered through the
  loader's native `META-INF/neoforge.mods.toml` `[[mixins]]` path). Both use a witness-based
  `Verdict` whose discriminating power is pinned by synthetic fixtures (red / green / not-attempted /
  self-contradictory / degraded / manual-registration).
- JPMS diagnostics: when the host ships Mixin as a named module without an opens edge, the sync path
  and the re-weave bridge report the exact `--add-opens org.spongepowered.mixin/...=ALL-UNNAMED`
  argument instead of a bare reflective failure.

### Changed
- `plugin-mixin` `MixinClassInfoSync` and `plugin-forge` `ForgeClassInfoSync` are thin adapters over
  the shared engine (previously two independent implementations of the same algorithm).

### Fixed
- Fabric `MixinClassInfoSync`: a failure between the field phase and the method phase leaked the
  already-added members (the rollback handle was built only after both phases succeeded). Covered by
  `ClassInfoMemberSyncTest#halfWayFailureRollsBackWhatWasAlreadyAdded`.
- Forge/NeoForge: adding an `@Inject` handler or a `@Unique` field to an existing `@Mixin` was
  rejected at reload (`Conform error ... please restart client`, then a
  `ClassInfo$Method.isUnique()` NPE) because the new members were invisible to the conform check.

### Notes
- Verified end to end on Forge 1.21.1 and NeoForge **21.1.265** (ModLauncher 11.0.5,
  sponge-mixin 0.16.4) plus the Fabric 1.21.1 probe. **NeoForge 26.x / FML 10+** (ModLauncher
  removed) and the NeoForge **production installer** launch path are explicitly unverified; a
  `--add-opens` requirement may apply there and must be re-tested (see `docs/status.md` §0.4 and
  `docs/neoforge/01-loader-and-classinfo-boundary-audit.md`).

## [0.2.4] - 2026-11-07

### Added
- `@RemoldReinit` `scope` (`SELF` / `INCLUDE_SUBCLASSES`, default preserves current behaviour):
  `SELF` reinitializes only exact declaring-class instances, with canonical host `Class`
  normalization so JBR shadow-`Class` rewriting cannot corrupt the filter after a structural
  redefine; static-field scope is ignored with a `[REINIT-SCOPE]` warn.
- `plugin-forge` `ForgeMixinHotSwap`: reflectively reload changed `@Mixin` templates and cascade
  re-weaving + `redefineDynamic` to loaded targets (Forge/ModLauncher).
- Seconds-scale verification probes: multi-mixin same-target (Fabric + Forge), `@Inject`
  self-evolution (cancellable / target-method switch / add-remove handler), `sourceBytecodeCache`
  real-path matrix, `LayoutGate` reject -> next-round recover E2E, scope-reinit, shadow-Class
  identity; `probeAll` aggregate task (not wired into `check`).

### Fixed
- `plugin-mixin`: added/renamed `@Inject` handler methods were rejected by `reloadMixin`'s conform
  check because `MixinClassInfoSync` ran after reload; sync now runs before reload with rollback
  when reload is rejected.
- `plugin-forge`: changed Mixin templates were `defineClass`'d while `MixinInfo` stayed stale, so
  target `@Inject` bodies never updated.
- `core` profiler: shared mutable transformer state caused reentrant `classReader` clobbering
  (`NullPointerException` / intermittent `ClassFormatError`); `transform` now uses per-call locals.
- `core` profiler/LibTool: stale static-field `Class` references (JBR shadow `Class`) are
  canonicalized at API boundaries; `toggleEntityProbe` catches `Throwable` and rolls back.
- `core` layout: type-change reject summaries no longer claim the reader scan failed.
- `plugin-arc`: `Injector` used the package-private `RemoldAgent.inst` across loaders; now uses
  public `RemoldAgent.getInst()`.

## [0.2.3] - 2026-11-06

### Fixed
- **Mixin 目标基线被二次织入污染（热更静默失效）**：外部重定义 / 基线捕获通道把 JVM 已织入的
  `classfileBuffer` 再交给 Mixin 桥，追加 hash 混淆的重复 `@Unique` 字段；这些字段写进基线缓存后，
  下一轮真实热更会被 LayoutGate 判成 `field(s) removed` 并整类拒绝（日志只有拒绝，编辑不生效）。
  基线捕获路径现在直接采用 JVM 输入字节，不再重织入。
- **实体探针开关污染热更基线**：`DynamicProfilerAPI.toggleEntityProbe` 的重转换走外部重定义通道，
  对已织入的 Mixin 目标同样二次织入。该重转换现在运行在 `RemoldAgent.enterInternalRetransform` 内：
  探针仍正常插桩/去插桩，但 `AnnotationTransformer` 不再改缓存；`exitInternalRedefine` 在 `finally`。
- **`redefineDynamic` 无基线时跳过布局门与 InitFix**：基线按
  `bytecodeCache → fetchOriginalBytecode → sourceBytecodeCache` 回退，三者全缺时 fail-closed；
  运行期字节等于基线的 no-op 分支（返回 `true` 但并未重定义）改为默认可见日志。
- **重试台账与注入冲突误判**：per-class 重试台账移出 redefine 的 `catch`，避免后处理失败被记成
  `REDEFINE-FAILED`；`injectNewClass` 遇到 `LinkageError` 时先校验已加载字节，冲突不再被当成成功。
- **源码基线未回滚 / 指纹口径错误**：未实际生效的类回滚 `sourceBytecodeCache`；磁盘指纹只记
  `Files.readAllBytes` 的原始字节，不含对齐/织入产物。
- **偏移漂移漏检与误报**：检测子孙类继承字段的漂移；漂移绑定按 `declaringClass#field` 去重，
  同名遮蔽字段不再互相顶掉；`LayoutPredictor` 归一化点分/斜杠类名。
- **L0 告警口径**：只在真正重定义成功的类上运行；删除 `@OnReload` 建议；聚合超过 5 个类时跳过
  实例枚举；继承字段的父类 `@RemoldReinit` 单独告警。
- **Fabric 插件 agent 参数拆分**：只按平台路径分隔符拆分，补跨平台覆盖。

### Added
- **L0 存量字段初值变更检测**：`InitializerDrift` 对本次重定义类的每个已有字段做 `<init>` 切片比对，
  检测"字段还在但初值变了"（`INIT-DRIFT`）；含实例门、继承字段措辞、聚合告警与
  `INSTANCE_ENUMERATIONS` 诊断。
- **真实环境端到端探针与证据**（`tests/fabric-mixin-probe/`）：
  - Fabric 1.21.1 主路径 C3：真实 `KnotServer` + 真实 `-javaagent`，加方法 / 加字段 / 连续两轮
    no-op / 修改 Mixin 类本身（`MixinHotSwap`），零 `INIT-DRIFT`；
  - 实体探针 C1+C2 联合复现：修复前基线出现重复 `@Unique` 字段且下一轮被 LayoutGate 拒绝，
    修复后基线不变、热更成功；
  - Forge 1.21.1（ModLauncher / ForgeGradle 7）端到端：目标类同时是真实 Mixin 目标，
    经 `plugin-forge` 跨 ClassLoader 重织入后 `@Unique`/`@Inject` 保留、InitFix 补字段成功。
- **新增回归测试**：Mixin 桥接调用计数（基线捕获/内部重转换不得调用桥、真实源码变更必须调用）、
  实体探针内部重转换上下文、L0 初值漂移、偏移继承漂移、`redefineDynamic` no-op 与 fail-closed 等。

### Changed
- 测试基线：JUnit 446 项（0 skipped / 0 failures），`fullCheck` 门禁不变；新增断言型探针
  `entityProbeToggleProbe` 等，探针与证据统一收在 `tests/fabric-mixin-probe/`。

## [0.2.2] - 2026-11-05

### Fixed
- **热更目标被布局预测副本顶掉（"加了字段却不生效"的真因）**：`LayoutPredictor` 用抛弃式加载器
  （以真实加载器为 parent、child-first）独立加载新字节码预测物理布局，而 `loadClassSnap` 按"最子层优先"
  选同名类，于是预测副本会盖掉活类。此后每一轮热更都在 redefine 一个从不初始化、也没有任何实例的死副本：
  日志照样打 `HotSwap successful`，但 InitFix 因"类未初始化"跳过补丁、`@OnReload` 也扫不到。
  现在预测副本（`LayoutPredictor.isEphemeralLoader`）不参与同名类仲裁，也不进入 `MountManager` 的包→加载器映射。
- **后处理阶段失败不再静默**：`triggerHotswapWith0` 由调度器以 `Future` 承载，其中抛出的异常会被完全吞掉，
  而 InitFix 补丁 / `@OnReload` 回调 / 缓存驱逐都排在 `redefineClasses` 成功之后。现在该入口兜 `Throwable`
  并显式报告；DEBUG 下另有 `[POST]` 首尾两行标示后处理是否进入与结束。

### Changed
- **Gradle Plugin Portal 退回后补齐英文文档**：`v0.2.1` 的 `publishPlugins` 已进入人工审核，被判定
  "lacks documentation in English" 并取消该次提交（官方邮件明确可复用同一版本号）。此前 `gradlePlugin.website`
  指向仓库根，而根 README 以中文为主，审核看到的就是中文。现在新增英文插件文档 `gradle-plugin/README.md`
  （坐标、DSL 选项、任务清单、环境要求），`website` 指向该文档，并在 `README.md` 顶部加英文摘要 + 指向
  `README_EN.md` / 插件文档的链接；重新 `publishPlugins` 后再由审核结果定论。
- **Gradle 脚本插件瘦身为薄壳**：`remold.gradle` / `remold.gradle.kts` 从 1,031 / 1,120 行的完整实现缩到 ~40 行，
  只负责把二进制插件 `io.github.i-hope1.remold` 挂到工程上；解析、任务注册与参数拼装全部收敛到 `:gradle-plugin`
  （此前是脚本 + 插件两套并行实现，且 README 与打包注释声称"只有一份"，与事实相反）。
  插件来源优先 `-Premold.pluginJar` / `REMOLD_PLUGIN_JAR`，否则按版本取 JitPack 坐标。
- **`RemoldExtension` 补齐脚本语法面**：`plugins(Object...)` 支持 `plugins(['arc'])` 展平、新增 `setPlugins`、
  `watchDir(Object)` 接受路径字符串；resolver 用 `project.file(...)` 归一字符串形式的 `watchDirs`。
- `gradle-plugin` 的 `processResources` 注释改为"随 jar 附带薄壳副本"，不再声称脚本是共享实现。
- **加载器集成从 core 迁出（`plugin-fabric`）**：`fabric.classPathGroups` 注入、`run/mods` 残留制品巡检与 `mods` 目录监听排除不再由引擎核心承担，改由 `remold-plugin-fabric` 通过 `HotswapPlugin` 的通用窗口实现；`core` 不再出现任何加载器专属的目录或属性约定。
- **`RemoldAgent` 拆分**：布局门判决、被删成员读者扫描、监控路径记账、监听线程、jar 解压、环境能力探测分别搬到 `LayoutDecisionEngine` / `RemovedMemberScanner` / `WatchPathRegistry` / `FileWatcherService` / `JarExtractor` / `EnvironmentProbe`；公共 API 与全部调用方保持不变。

### Added
- **残留构建 JAR 从"告警"升级为"隔离"**：`plugin-fabric` 在 premain 阶段把 `run/mods` 中与本工程同 modId 的 JAR 就地改名为
  `.jar.remold-disabled`（只改名不删除）。原因：同 modId 的打包 JAR 会让加载器把它当作开发中模组的候选容器，
  实际可能运行 JAR 里的旧字节码而忽略 `build/classes`，且不报错——仅告警无法阻止这种"改了没反应"。
  只处理同 modId 制品；改名失败退回告警；`-Dremold.agent.mods_quarantine=false` 关闭。
- `HotswapPlugin` 新增三个默认方法：`onPremain(String agentArgs)`（插件发现后、`init` 前）、`onWatchPathsChanged(Set<Path>, Set<Path>)`、`isWatchPathIgnored(Path)`（监听排除投票）。
- 新增模块 `:plugin-fabric`（`remold-plugin-fabric.jar`），Gradle 侧检测到 Loom 系生态时自动挂载（`-Premold.autoFabric=false` 可关闭）。
- 新增 `tests/src/remold/PluginWatchPathTest`：锁住"core 无加载器专属排除规则 / 插件投票被采纳 / 插件抛异常不中断路径判定"。

## [0.2.1] - 2026-11-03

### Added
- **Minecraft Forge & NeoForge 统一自适应插件 (`:plugin-forge`)**:
  - 新增扩展插件 `:plugin-forge`（`remold-plugin-forge.jar`），提供 `remold.HotswapPlugin` SPI 实现，支持 `forge` 与 `neoforge` 双别名挂载；
  - 跨 ClassLoader 穿透重织入（`ModLauncherMixinBridge`）：解决 ModLauncher / NeoForge 模块化类加载器与 Agent 间的 ClassLoader 隔离，穿透执行 Mixin 增量重织入；
  - 事件总线自动刷新（`ForgeEventBusRefresher`）：监听重定义批次，自动识别 `@SubscribeEvent` / `@EventBusSubscriber` 的监听器增删，并在 `EVENT_BUS` 上自动注销与重新注册；
  - Gradle 脚本（`remold.gradle`/`remold.gradle.kts`）自动识别 Forge/NeoForge 生态（`autoForge`），并自动向 ModDevGradle（`runs.client`）与 ForgeGradle（`minecraft.runs.client`）注入热重载探针参数；
  - GitHub Release CI 自动化打包并发布 `remold-plugin-forge.jar`。
- **Fabric Loom 原生 Application 启动与守护进程解绑**:
  - 模板默认配置 `loom.runs.configureEach { preferGradleTask = false }`，解除游戏运行对 Gradle 守护进程（Daemon）的独占锁定，转为原生 Application 启动；
  - 自动化同步 `Minecraft Client` 与 `Minecraft Server` 的 BeforeRunTask 为 `deployArtifact`，运行前自动将最新构建产物同步至 `run/mods`；
  - 优化 `Minecraft_Client.xml` 与 `Minecraft_Server.xml` 的 JVM 参数同步机制，使用 `Matcher.quoteReplacement` 原位更新 `-javaagent`，杜绝重复追加与 regex 符号转义损坏。
- **IDE 原生编译目录实时监控 (`out/production`)**:
  - 脚本层自动探测并创建工程根目录下的 `out/production`，纳入 `-javaagent` 监控目录表；
  - `RemoldAgent` 增强：显式指定未建的 `out/production` 时自动创建，当监控包含 `build/classes/...` 时自动向上查找到项目根目录探查并挂载 `out/production`；
  - 在 IDEA 中通过单文件编译快捷键（`Ctrl + Shift + F9`）编译的 class 改动能直接在 200ms 内触发热重载，无需等待 Gradle 完整构建。
- **测试套件与守卫**:
  - 新增 `ForgePluginTest` 与 `WatchPathTest`，测试基线提升至 403 个 JUnit 测试；
  - 规范状态标记扫描 (`verifyDocStatusMarkers`) 将 `plugin-forge/src` 纳入守卫范围，全量代码与客观设计文档 100% 保持无易腐标记。

## [0.2.0] - 2026-11-02

### Added
- **Minecraft Fabric & SpongePowered Mixin 生态支持**:
  - 新增扩展插件 `:plugin-mixin`（`remold-plugin-mixin.jar`），支持 `@Mixin` 目标类重织入与级联重定义；
  - 新增开箱即用的 Minecraft Fabric 模版 `minecraft-fabric-template`，支持 Loom 自动注入与热重载；
  - 运行时标准 JVM 能力探测（`EnhancedHotswapGate`），在非增强 JVM 下自动摘批降级，避免崩溃。
- **Arc 全套资源运行时热重载 (`:plugin-arc`)**:
  - 贴图同尺寸原位直刷（Tier 1）与运行期新增贴图动态注册；
  - 字体（woff/ttf）按文件名精确路由至 UI 槽位；
  - 多语言国际化 Bundle 按 locale 父链路由并安全回写 `UnlockableContent` 内容缓存；
  - 音效与音乐原位重载（句柄复用、内存释放与平滑播放恢复）；
  - 内置着色器原位重新编译回写。
- **成员删除读者分析与分派安全门 (`RemovedMemberReaders`)**:
  - 实现基于 JVMS 5.4.3.2 向上解析与 JVMS 5.4.6 向下分派的批次外读者分析纯函数；
  - 精确区分未决悬空（`NoSuchFieldError`/`NoSuchMethodError`）、抽象方法缺失（`AbstractMethodError`）、静态性翻转（ICCE）与合法回退（Override 回退或父类同名字段接住）；
  - 扫描未完成时安全熔断，阻断陈旧代码破坏；
  - 编译期常量（`ConstantValue`）安全放行。
- **物理内存布局预测器与漂移安全门 (`LayoutPredictor` / `SuperclassDriftGate`)**:
  - `LayoutPredictor` 通过独立抛弃式 ClassLoader 事前干净加载预测物理布局（实测与 DCEVM 布局逐字节 100% 一致）；
  - `SuperclassDriftGate` 检测并阻断 `LAYOUT_DRIFT`、`SUPERCLASS_FIELD_DRIFT` 与 `DELETED_FIELD_OFFSET_CONFLICT`；
  - 预注入整条非 JDK 祖先链，防御 package-private 运行时包隔离访问异常；
  - 访问器自愈实测证明（`Field.get` 与 `MethodHandle` 自动自愈，仅拦截固化偏移的 `VarHandle` 与 `Unsafe`）。
- **第三方实例级缓存驱逐 SPI (`ReflectionCacheManager`)**:
  - 提供 `ReflectionCacheEvictor` SPI，在类重定义成功后自动驱逐实例级元数据缓存；
  - 内置 Jackson `ObjectMapper`、Gson `Gson` 与 Arc `Json` 实例级驱逐器。
- **Lambda 表达式增强对齐与单向捕获桥 (`LambdaAligner`)**:
  - 新增单向捕获桥，支持安全删除捕获变量；
  - 支持新增捕获的纯源重放（字面量常量、`static final`、`final` 实例字段、可折叠算式、构造器参数经 final 字段）；
  - 引入运行时常量访问器登记表（`RuntimeConstants`），支持 `Scl.scl()` 及带参形态 `Scl.scl(float)`；
  - 引入 LVT 形参名定捕获身份，拦截同签名换序的静默错值；
  - 骨架指纹与 consumer 偏好拆开同形 lambda，消除多轮静默串位。
- **字段描述符类型变更热重载 (`LayoutGate` / `@RemoldReinit`)**:
  - 当字段类型发生变化（oldDesc != newDesc）且批次外无悬空读者时，在堆上无实例或标有 `@RemoldReinit` 时直接放行；
  - 自动清空旧类型 `REINIT_APPLIED` 指纹缓存，重定义后由 InitFix 安全写入新类型的初始值；若有实例未标 `@RemoldReinit` 则给出明确引导文案。
- **构建与测试体验提速与开发者引导**:
  - 脚本与 Gradle 插件自动为 `JavaCompile` 注入全量调试符号（`debug = true`, `source,lines,vars`），为 LVT 形参捕获与参数回溯提供高精度符号支撑；
  - 为子模块增设本地 JitPack 兼容发布通道（`com.github.I-hope1.Remold:*:v<ver>`），支持下游模版在尚未发布远程 Tag 时无缝本地联调；
  - 为 Minecraft Fabric、Mindustry 及示例工程补充系统化的「动手试试」系列引导教程注释；
  - 新增常驻 Javac 守护进程 (`JavacDaemon`)，测试夹具编译提速 60x（2370ms → 35ms）；
  - 新增 Gradle 插件封装模块 `:gradle-plugin`（`io.github.i-hope1.remold`）；
  - 新增 GitHub Tag 自动化 Release 工作流（`.github/workflows/release.yml`）；
  - 测试套件扩充至 397 个 JUnit 测试，持续守卫架构不变量。

### Changed
- 基础许可证切换为 Apache-2.0（插件模块保持各自生态兼容许可）；
- ASM 统一升级至 9.11.1，单一真相源配置于 `gradle.properties`；
- 存活实例枚举后置到重定义之后，彻底关闭枚举时刻与重定义时刻之间的并发实例化缝隙；
- `@RemoldReinit` 增设生效点名日志，收紧重置时机至初值表达式变动；
- Arc Json 缓存驱逐器移入 `:plugin-arc`，核心引擎不再反向持有 Arc 外部知识。

## [0.1.3] - 2026-10-24
- 修复 `@OnReload` 回调早于 InitFix 补丁的时序颠倒缺陷；
- 修复 IDEA 运行配置中 Agent 与插件 Jar 路径统一落到 `.gradle/remold/`；
- 识别并明确提示同一编辑被反复拒绝的循环；
- 补充 Mindustry PNG 资源热更与 Fabric 模版演示。

## [0.1.2] - 2026-10-23
- 完善模版配置与发布流程收敛。

## [0.1.1] - 2026-10-23
- 将 `remoldVersion` 收敛至 `gradle.properties` 作为单一真相源。

## [0.1.0] - 2026-10-23
- 初始版本发布：InitFix 存量初始化与匿名类拓扑对齐引擎。
