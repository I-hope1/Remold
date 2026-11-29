# Remold 对抗测试体系 · 真缺口台账（按 (P0 × 静默损坏/崩溃风险 × 成本) 排序）

> **文档类型**：审计记录（本轮覆盖审计得出的缺口清单与施工建议；实现状态以 [`docs/status.md`](../status.md) 为准）

本文件是批次 A 的第 3 份交付物。每条缺口都来自 [`00-coverage-map.md`](00-coverage-map.md) 的
`GAP`/`PARTIAL` 行，并给出：**为何现有测试不覆盖（证据）→ 最小可判定终局 → 是否需要 DCEVM → 归属批次**。
判定口径与四类 Oracle 见 [`01-oracle-contract.md`](01-oracle-contract.md)。

**排序键**：`P0`（直接对应已知风险/发布门禁）> `崩溃 / 静默数据损坏` > `回归保护缺失` > `成本低`。
成本只按"新写代码量 + 需要的运行时"估，不含等 CI 的时间。

---

## 1. 缺口总表

| # | 优先级 | 缺口 | 风险形态 | 为何现有测试不覆盖（证据） | 最小可判定终局 | DCEVM | 批次 | 成本 |
|:--:|:--:|:--|:--|:--|:--|:--:|:--:|:--:|
| 1 | **P0** | 类型变更默认放行路径的存量实例终局（T02.10） | **静默错误值 / 日志声称与实际相反** | `8263b13` 已默认放行（`LayoutDecisionEngine.java:276-320`），但唯一端到端探针 `TypeChangedFieldResetProbe.java:176-178` 仍断言默认 `LAYOUT-REJECT`（期望过期）；`FieldTypeChangeInitFixTest.java:101` 只断 `PatchReport`（代理信号） | JBR 21 复跑 `fieldTypeMatrixProbe` + `typeChangedFieldResetProbe`，对"可赋值旧值"格写死：`assertSame(oldObj, peek())` 或 `assertEquals(newCtorValue, peek())` 二选一，并在注释点名依据 | ✅ | C | 低 |
| 2 | **P0** | JBR 25 真机 VM 崩溃回归（T10.15，风险 13 残余①） | **进程级死亡（不可捕获）** | 门禁只证明"畸形字节不送进 JVM"（`RedefineEntryGateTest`）；`docs/status.md` 以"本机无 JBR 25"为由不测，而本机已有 `ext25`（25.0.4.1） | 子进程内最小 agent + `redefineClasses(截断/名不符字节)`，断言"进程存活 + 有 `[BYTECODE-GATE]` warn + 旧类仍可调用" | ✅ JBR 25 | B | 低 |
| 3 | **P0** | 字节码级 fuzz：CP 合法但指令非法 / 栈不平 / 缺 `Code`（T10.11） | **崩溃或半完成状态** | 入口门只 `ClassReader.accept` 不校验指令流（`RemoldAgent.java:2869-2884`）；全仓 `grep -ri fuzz` = 0 | 三类坏指令各一次 `redefineClasses`：断言 (a) 抛 `LinkageError` 而非崩 VM，(b) 旧版本实例仍可调用，(c) 随后一轮合法热更成功 | ✅ | B | 低 |
| 4 | **P0** | 序列化路径（T03.7 / T06.6） | **静默丢值（新字段 0/null）** | 全仓 `ObjectOutputStream` = 0 命中；`LambdaBytecodeScanner.fixDeserializeSwitch` 无任何测试指向 | V1 序列化 → redefine 到 V2（新增字段）→ 反序列化 → 断言新字段终值（`readObject` 覆盖 / 默认值 / `InvalidClassException` 三选一写死）；再补一档"热更前创建的 `ObjectInputStream` 继续读" | ✅ | E | 低 |
| 5 | **P0** | `Class.getDeclaredFields()` 内容/偏移一致性（T04.3） | **静默错误读数（序列化/反射框架的时钟源）** | 两个探针**刻意回避**该 API 并写明理由（`ShadowFieldInitFixProbe.java:31-36`、`AnonFieldShapeProbe.java:22-24`），无任何断言把它钉死 | redefine 后断言 `getDeclaredFields()` 的 `name/type` 集合 == V2 字节声明；**偏移单独报读数不设断言**（口径由读数决定） | ✅ | D | 低 |
| 6 | P1 | 类级泛型签名检测缺位（T04.5） | **静默旧值且无 WARN** | `docs/offset/01-offset-and-reflection-cache.md:258-262` 自认 `collectMemberMetadataDrift` 不比 `ClassNode.signature` | `metadataDriftWarnProbe`（已挂 `check`）加一条：类级 `Signature` 变化必须 WARN 点名含类名 | ❌ 纯字节比对 | D | 低 |
| 7 | P1 | `CallSite` 三族跨 redefine（T04.9） | 旧调用路径指向旧实现（或 `ConstantCallSite` 契约行为被误判为缺陷） | `ConstantCallSite` 只出现在生产 `HotswapBridge`；测试只有描述符字符串，无 API 级用例 | `ConstantCallSite` 指向 V1 方法 → redefine 改体 → 断言调用落新体；`setTarget` 抛 `IllegalStateException` 作为已知契约断言 | ✅ | D | 低 |
| 8 | P1 | `Proxy` 动态代理 + 接口演化（T06.5） | 旧 Proxy 实例调新方法 → `AbstractMethodError` / 陈旧 `Method` | `newProxyInstance` 20+ 处全为打桩（`RedefineEntryGateTest.java:658` 等），无"接口 redefine 后旧 Proxy 调用"用例 | V1 接口 → 建 Proxy 实例 → redefine 接口加/删方法 → 断言旧实例调用新方法的异常类型 + 重建后行为 | ✅ | D | 中 |
| 9 | P1 | GC / 堆上限 / Metaspace（T09.1-T09.3） | **崩溃在 redefine 里不可报告**；"5x Metaspace"无读数 | 唯一 GC 读数 0ms（`docs/vcs/06-b1-gc-baseline-readings.md:52-60`，分辨率限制、采样在 settle 前）；所有探针 `maxHeapSize=1g`；`metaspaceGrowthProbe` 存在但不在 `probeAll`/CI，`docs/` grep `metaspace` = 0 | ① `metaspaceGrowthProbe` 跑一次落盘 min/median/max（含 Plain JBR 消融）；② `-XX:MaxMetaspaceSize=64m` / `-Xmx64m` 下连跑 50 轮，断言失败可报告（warn/`PatchReport`）而非 `OutOfMemoryError` 崩在 JNI/JVMTI | ✅ | E | 低-中 |
| 10 | P1 | 100 / 1000 轮连续热更 + 失败混入（T11.2、T11.3） | 无回归保护：长跑收敛未验证 | `VcsGcBaselineProbe.java:45` 的 `PHASE_ROUNDS=30` 是 `private static final`，无法参数化；失败混入每个形态只 1 次 | 把 `PHASE_ROUNDS` 接成 `-DvcsGcProbe.rounds=N`，加 `-DvcsGcProbe.failEvery=K`；断言每轮链前进 1 代、失败轮不改 head/seq、30→300 轮后台账不线性增长 | ✅ | F | 低 |
| 11 | P1 | `<clinit>` 进行中触发热更（T03.9） | 半初始化对象被写入 / 违反未初始化守卫 | 只有"未初始化宿主 → 跳过"的用例（`CrossClassInitFixProbe.java:58-60`），无并发 `<clinit>` | 线程 A 在 `<clinit>` 内阻塞，线程 B 触发热更：断言未初始化类不被写入、不产生半初始化对象、守卫命中 | ✅ | E | 中 |
| 12 | P1 | `-Xint` / `-Xcomp` × 风险 34（T12.9） | 解释执行下"看起来能读到新值"，掩盖 deopt 依赖 | 全仓 0 命中；现有 deopt 结论只在默认分层编译下取得 | `static-rewrite-probe` 加档：`-Xint` 下非 enhanced 改 `static final` 必须仍拒绝；`-Xcomp` 下断言读者已编译形态 | ✅ + 标准 JDK | F | 低-中 |
| 13 | P1 | JDK 11 运行时前提未验证（T12.6） | 「运行期下限 JDK 11」是未验证前提 | 只有厂商字符串识别（`EnhancedHotswapGateTest`）；本机无 TravaJDK/DCEVM 11 | 取到 TravaJDK 11 后跑 `p05Probe` + `twoPhaseProbe`；取不到就把前提降级为"未验证"并登记 | ✅ TravaJDK 11 | F / Lead | 中-高 |
| 14 | P2 | 匿名类闸门负向夹具（T08.12） | 上限/超时闸门从未被负向击穿 | `MAX_ANON_PER_HOST` / `ALIGN_TIMEOUT_MS` 有实现，但无 `maxLevel>4 + strict` 负向夹具 | 构造超限宿主 → 断言整族 fail-closed + 点名原因；超时用例断言拒绝而非挂死 | ❌ 单元级 | C | 低 |
| 15 | P2 | 元数据异常灵敏度（T10.13） | 4 种损坏只有 2 种能被捕获，其余静默忽略 | `docs/offset/01-offset-and-reflection-cache.md:214-220` 已登记边界，无用例锁定该边界 | 对 4 种损坏逐种断言"能捕获→WARN / 不能捕获→值仍正确"，把边界写成断言 | ❌ | D | 低 |
| 16 | P2 | 包级/模块边界（T10.16、T12.11） | 密封包、缺 `--add-opens` 时降级不明 | `RedefineEntryGateTest.java:104-118` 只覆盖包名不符；`ModuleOpener` 无单测 | 子进程**不传** `--add-exports` → 断言 `ModuleOpener` 后 InitFix 仍能定义 hidden class，失败路径是 warn 而非 `IllegalAccessError` | ✅ 模块化 JVM | F | 低 |
| 17 | P2 | 共享/循环对象图跨多轮（T02.15） | 共享被复制、循环断链 → 静默语义错误 | 无任何对象图用例（§4.3 形态现成） | §4.3 的最小对象图 + 多轮热更，按 I 类 Oracle 断言 | ✅ | C | 低 |
| 18 | P2 | 旧栈帧行为（T06/§5） | 热更瞬间在执行的旧帧跑旧体 vs 新体不明 | 无载体；`docs/runtime/03` 只测 drain 尾延迟 | 递归/长循环方法 + 热更，断言旧帧跑完旧体、下一次调用走新体（需显式时间窗） | ✅ | F | 中 |
| 19 | P2 | 构建触发器/看门狗长跑（T11.8、T11.9） | soak 输入侧不稳定 | `buildTriggerProbe` 不在 `probeAll`；看门狗只有时钟驱动单测 | 注入 N 次 marker + 停滞，断言不重复触发、不误判超时 | ❌ | F | 低 |
| 20 | P2 | 大规模夹具（1M 实例 / 真实工程规模） | 迁移性能与峰值只在 lab 小夹具上测 | 现有最大 50k 实例（`TwoPhaseProbe`）/16MB（VCS）；1M 读数在文档非门禁 | 可选：把 1M 实例探针接成 `-Dscale=1m` 的按需任务，断言耗时/内存在预算内 | ✅ | F | 中 |

图例：`✅` 需要 DCEVM/JBR（增强重定义）；`❌` 纯 JVM 或单元级即可。批次列 B/C/D/E/F 对应战役批次写域。

---

## 2. 按批次归并（直接当任务分解用）

| 批次 | 必做 | 建议一并做 |
|:--|:--|:--|
| **B**（T10 恶意输入） | #2 JBR 25 崩溃回归、#3 字节码 fuzz | #15 元数据异常灵敏度 |
| **C**（T02 对象图） | **#1 类型变更默认路径终局（最高优先）** | #17 共享/循环对象图、#14 匿名类闸门负向夹具 |
| **D**（T04/T06 缓存与旧调用） | #5 `getDeclaredFields` 口径、#6 类级签名检测、#7 `CallSite` 三族 | #8 Proxy 接口演化 |
| **E**（T03 并发 + T09 GC） | #4 序列化、#9 GC/堆/Metaspace、#11 并发 `<clinit>` | — |
| **F**（T11 soak + T12 环境） | #10 轮数参数化 + 失败混入、#12 `-Xint/-Xcomp` | #13 JDK 11 前提、#16 模块降级、#18 旧栈帧、#19 触发器、#20 规模 |

**接线缺口（跨批次，Lead 决策）**：本表 20 条里有 16 条落在"仅手动探针"档（见覆盖矩阵 §0 F5）。
建议在批次交付后由 Lead 决定哪些下沉进 `check`/`e2eProbe`/CI；至少 `#1`/`#5`/`#6` 是低成本可进门禁的。

---

## 3. 证据缺口 vs 实现缺口（避免误读）

- 本台账只登记**证据缺口**（没有用例/门禁），不登记实现缺陷。实现状态与残余风险在 [`docs/status.md`](../status.md)。
- `PARTIAL` 行不进本表，但它们的共同问题是**断言停在代理信号**（`PatchReport`、日志行、调用成功）。
  批次 B–F 若触碰这些文件，应顺手把代理信号替换成 §01 契约里的终局断言。

## 4. 明确不修（机制边界，写进用例的"已知边界"注释即可）

枚举常量集合/顺序的运行期修复、类级泛型签名刷新、`Class.reflectionData` 反射入侵、同名遮蔽字段的父类槽位污染
（上游 JBR）、无绑定方法引用的跨代身份、非 enhanced 下已折叠 `static final` 的读者可见性、
`ConstantCallSite.setTarget`。逐条依据见 [`01-oracle-contract.md`](01-oracle-contract.md) §10 与
`docs/runtime/04`、`docs/runtime/05`、`docs/offset/01`、`docs/status.md`（风险 31/34）。

## 5. 文档漂移（供 Lead 修，不在批次 A 写域内）

| # | 漂移 | 证据 | 建议处置 |
|:--:|:--|:--|:--|
| D1 | `docs/status.md` 风险 13 残余①「本机无 JBR 25」 | 本机 `/home/ubuntu/deopt-study/jbr/ext25` = 25.0.4.1 | 改为"可复现但未纳入回归"，并挂 #2 |
| D2 | `docs/status.md` 说 `p05-probe` 是 JBR 17/21 | `.github/workflows/ci.yml:142` = `['17','21','25']` | 按 ci.yml 改为 3 腿 |
| D3 | `AGENTS.md` 把 JDK 11 列为运行时前提 | 无任何运行时证据（#13） | 降级表述或补证 |
| D4 | CI 任务名 "Test Matrix javac 8/11/17/21/25" 易读成运行时矩阵 | 实际是**编译器**矩阵（`tests/build.gradle:302-330`） | 在 `docs/testing-guide.md` 明写两轴区分 |
| D5 | `docs/adversarial/00-program.md` §2 机制事实「旧值不搬移 / 按新构造器初值重置」 | 可赋值时 DCEVM 保留旧值（M2） | 按 [`01-oracle-contract.md`](01-oracle-contract.md) §2 M2/M3 拆分表述，待 #1 复跑后定稿 |
