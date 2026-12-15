# 15 Custom Migration（显式业务迁移）设计规格

> **文档类型**：设计规格（只写规格与契约；实现状态、优先级与路线图排期以 [`docs/status.md`](../status.md) 为准）

本文定义 Remold 的显式 **Custom Migration（自定义迁移）** 架构规格：当存量实例的字段演进依赖业务语义（多字段联合推导、字段重命名/拆分/合并、受控数据格式转换）而超出字节码静态切片边界时，由开发者声明受控迁移逻辑，并与 Remold 现有的两阶段重定义（`StageASkeleton` + `TwoPhaseCoordinator`）、JVMTI 线性堆扫描（`LibTool`）及安全门体系协同工作。

---

## 0. 定位、既有机制分工与不可逾越的底线

### 0.1 与既有显式通道的清晰边界

| 机制 | 触发范围 | 数据来源 | 写入执行方 | 典型场景 |
|:--|:--|:--|:--|:--|
| 自动 InitFix（[`01`](01-safety-gate.md)~[`03`](03-runtime-driver.md)） | 本轮新增字段（及台账未决） | 构造器直线安全切片 | `InitFix`（条件 CAS） | 常量、简单纯表达式、安全参数回溯 |
| `@RemoldReinit`（[`03`](03-runtime-driver.md) §4） | 扩展候选集 / 覆写协议 | 构造器直线安全切片 | `InitFix`（条件 CAS / `KIND_FORCE`） | 已有字段强制重跑安全初值 |
| `@HotswapInit` T4（[`09`](09-hotswapinit-design.md)） | 本轮新增**单个**字段 | 类内静态生产者 `hotswapInit$<field>` | `InitFix`（条件 CAS） | Kotlin `?.`/`?:`、读配置、单新增字段逃生口 |
| `@OnReload` | 每次重定义后生命周期回调 | 用户回调代码 | 用户代码自行读写 | 每次热更刷新缓存、重建外部索引 |
| **Custom Migration（本文）** | **精确绑定 Schema 指纹的跨版本数据演进** | **只读 `OldStateSnapshot` + `MigrationFunction`** | **Remold 校验后条件 CAS 提交** | **多字段联合计算、字段重命名/拆分/合并（读 Stage A 旧字段）、严格版本门控** |

一句话分工：仅补单个新增字段且只需读当前存活字段时优先用 `@HotswapInit`（零快照成本）；涉及**读取即将被删除的旧字段（重命名/拆分/合并）**、**多字段受控快照与先验后写**、或**精确 Schema 版本指纹门控**时使用 Custom Migration。

### 0.2 核心安全底线与五条不变量约束

1. **安全门绝不绕过**：迁移函数只解决业务数据语义问题，**不得绕过任何 JVM 结构或安全门**。`LayoutGate`、`SuperclassDriftGate`、`RemovedMemberReaders`、`AnonClassAligner`、`LocalClassGuard` 与枚举安全门（`D-ENUM-1`）优先执行；任一安全门拒绝时，即使存在匹配的迁移函数，仍必须进入 Tier 3 拒绝。
   - **重命名 / 拆分 / 合并与 `RemovedMemberReaders` 的关系**：涉及删除旧字段的迁移**不构成对删除门的豁免**。仅当 `RemovedMemberReaders` 完成全量扫描（`walkComplete == true`）且判定批次外无读者（`WAIVE_NO_READERS`）时，才允许进入 Stage A（保留旧字段供迁移读取）→ Stage C（收敛删除旧字段）；扫描未完成（`NOT_SCANNED`）或存在批次外读者时无条件拒绝。
2. **五条不变量逐条对齐**：
   - **不变量 1（未初始化守卫）**：`UNSAFE.shouldBeInitialized(clazz) == true` 时跳过全部迁移执行。
   - **不变量 2（弱键防泄漏）**：迁移注册表与待执行迁移计划均按弱引用索引（`WeakHashMap<ClassLoader, ...>` + 类名字符串），**禁止**任何全局注册表或计划对象持有 `Class<?>` 强引用。
   - **不变量 3（`PatchReport` 解耦）**：迁移报告只记录类名字符串、字段名字符串、Schema 指纹字符串、实例计数与状态枚举，**禁止**持有目标实例、`Class` 或 `ClassLoader` 引用。
   - **不变量 4（`LinkageError` 熔断）**：迁移执行期抛出 `LinkageError` 立即中止当前类（沿用 `BootstrapMethodError` 非 `LinkageError` cause 的窄隔离例外）。
   - **不变量 5（失败注销）**：Stage A 重定义失败时立即弹出并注销暂存的迁移上下文。

---

## 1. 底层数据采集决策（ADR-MIG-1：禁用 `FollowReferences` 主路径）

Custom Migration 的旧态采集与实例收集**统一复用现有线性堆扫描路径**（`LibTool.getInstances` / `LibTool.getInstancesBatch`，底层为 `IterateOverInstancesOfClass` / `IterateThroughHeap`），配合 **Stage A 保留「旧 ∪ 新」字段并集**的既有契约（[`04-target-design.md`](04-target-design.md) §1），在 Java 层通过 `Unsafe` / 生成访问器按字段 offset 直接读取并构造只读 `OldStateSnapshot`。

**明确禁止**在迁移主路径中使用 JVMTI `FollowReferences`（无论是用于抓取快照，还是用于反查引用者做“构造新对象 + 改写引用”的对象替换）。依据真实 JBR 21.0.8 同进程实测（完整读数与复现命令见 [`16-follow-references-probe-results.md`](16-follow-references-probe-results.md)）：

1. **全堆边回调风暴 + `GetObjectsWithTags` 二次方退化**：JVMTI `FollowReferences` 的 `klass` 参数过滤的是**被引用方**而非引用方；抓取目标类引用字段必须传 `klass = nullptr`，触发全堆所有引用边回调（20 万背景节点堆上约 180~195 万次回调）。同时回调只提供 `tag_ptr` 而非 `jobject`，为关联实例与引用字段值必须给每个实例及被引用对象分配独立 Tag，导致 `GetObjectsWithTags` 随 Tag 数呈 $O(T^2)$ 增长（`N = 5,000` 时 `FR-Full` 中位数耗时为 `Iterate+Unsafe` 的 **33.9×**）；而逐对象调用 `FollowReferences(initial_object)` 会制造 `N` 次独立 Safepoint（约 `0.05 ms/实例`）。
2. **无法封闭 `MIG-X07` 并发窗口**：`FollowReferences` 回调在 Safepoint 内严禁调用 JNI/Java 代码，`MigrationFunction`（P2）和提交（T2）必须在离开 STW 后执行，无法阻止业务线程在 `P1 → P2 → T2` 窗口内修改源字段。
3. **GC Root 盲区导致对象替换在 JVM 语义上不可闭环**：`FollowReferences` 对线程栈局部变量（`STACK_LOCAL`）、JNI 引用与 Monitor 锁返回 `referrer_tag_ptr == nullptr`，无法原子改写；仅改写堆字段引用会必然导致新旧实例身份分裂（split-brain）与 `synchronized` 锁互斥破坏。

`FollowReferences` 仅保留在诊断与测试取证路径（如 `LibTool.getReferrers` / `getStrongReferrersAsWeak` 用于排查共享引用或泄漏）。

---

## 2. 三级迁移分层

| 分层 | 启用方式 | 准入条件 | 处置策略 |
|:--|:--|:--|:--|
| **Tier 1：自动迁移** | 默认启用 | 静态切片安全（常量、直线安全表达式、参数回溯）或 `@HotswapInit` 单字段逃生口 | 沿用现有 InitFix 路径 |
| **Tier 2：Custom Migration** | 显式声明/注册 | 全部 JVM 安全门通过（含删旧字段时的 `WAIVE_NO_READERS`），且存在与 `(fromFingerprint, toFingerprint)` 精确匹配的迁移器 | 按 §4 两阶段协议执行受控快照、计算、校验与条件提交 |
| **Tier 3：安全拒绝** | 安全底线（fail-closed） | 任一 JVM 安全门拒绝、存在批次外旧字段读者、扫描未完成、Schema 指纹不匹配、预算超限或无匹配迁移器 | 拒绝热更或中止于 Stage A 并经统一出口 `warn` |

---

## 3. Schema Fingerprint 规范与双入口绑定契约

### 3.1 规范化 Schema Fingerprint

为避免手写 `"v1"` / `"v2"` 弱标签在类演进到 V3 后发生错配套用，同时避免修改方法体/行号导致指纹无谓抖动，定义类的规范化结构指纹：

1. **提取范围**：该类自身及全部非 `java/lang/Object` 超类的**非 `static`、非 `synthetic` 实例字段**（按继承层级从根到子分段，每层内按字段名升序排序）。
2. **规范文本**：每条字段编码为 `<ownerInternalName>#<fieldName>:<descriptor>:<F|M>`（`F` = `final`，`M` = 非 `final`），以 `\n` 连接。
3. **指纹值**：`sha256Hex(canonicalText)` 的前 16 字节（32 位小写十六进制）或完整 64 位十六进制（API Design 定稿时固定一种长度）。
4. **不变性**：修改方法体、重排字段声明顺序、修改注释/行号/非影响布局注解**不改变** `SchemaFingerprint`；增删实例字段、改字段类型描述符、改 `final` 修饰符或父类实例字段布局变化**必然改变** `SchemaFingerprint`。

### 3.2 双入口绑定（零手抄哈希 + 弱引用安全）

为兼顾日常热更体验与框架集成能力，提供两套等价入口，统一收束到同一内部模型 `MigrationBinding`：

#### 入口 A：声明式内联绑定（推荐业务侧使用）

开发者在 V2 类中（或独立迁移器类上）通过静态方法声明迁移，用可读的字段签名集合表达源/目标契约，由框架在 `transform` 期自动对账真实旧/新字节码的 `SchemaFingerprint`：

```java
public class PlayerRecord {
    int level;
    int experience;
    long totalExperience;
    String tagPrefix;
    String tagSuffix;

    @RemoldMigration(
        reads  = { "level:I", "experience:I", "rawTag:Ljava/lang/String;" },
        writes = { "totalExperience:J", "tagPrefix:Ljava/lang/String;", "tagSuffix:Ljava/lang/String;" }
        // 可选：精确锁死全类指纹 fromSchema = "...", toSchema = "..."
    )
    private static MigrationResult migrateV1ToV2(OldStateSnapshot old, MigrationContext ctx) {
        int lvl = old.getInt("level");
        int exp = old.getInt("experience");
        String raw = old.getRef("rawTag", String.class);
        int sep = raw == null ? -1 : raw.indexOf(':');
        return MigrationResult.builder()
            .setLong("totalExperience", lvl * 1000L + exp * 3L)
            .setRef("tagPrefix", sep >= 0 ? raw.substring(0, sep) : raw)
            .setRef("tagSuffix", sep >= 0 ? raw.substring(sep + 1) : "")
            .build();
    }
}
```

- **自动精确绑定规则**：
  - `reads` 中的每个 `name:desc` 必须在**旧字节码（V1）**中精确存在；
  - `writes` 中的每个 `name:desc` 必须在**新字节码（V2）**中精确存在，且属于**本轮新增字段**（非覆写既有未变字段，除非显式开启覆写策略并声明）；
  - 若 V1→V2 完成后类继续演化到 V3（如 `rawTag` 在 V2→V3 时已不存在于旧字节码，或 `writes` 字段在 V3 已不再是本轮新增字段），`transform` 期自动判定该迁移器**不适用于 V2→V3**，杜绝跨代错配；
  - 若显式提供 `fromSchema` / `toSchema`，则要求与真实旧/新全类 `SchemaFingerprint` 逐字节相等（`MIG-X03`）；
  - 迁移方法必须是 `static`、非 `abstract`/`native`，可用 `private`（由伴生类或受控 `MethodHandles.Lookup` 调用），且不得递归调用本类待迁移目标字段。
  - **批次级共享准备（可选）**：允许配对声明 `@RemoldMigrationPrepare` 无参静态方法，每轮热更仅执行 **1 次**并把只读结果注入 `MigrationContext.sharedState()`，避免在 $N$ 个实例上重复读配置或查表（复用 [`09-hotswapinit-design.md`](09-hotswapinit-design.md) §2.2 的基数分离原则）。

#### 入口 B：编程式注册 API（面向框架/插件）

```java
MigrationHandle handle = RemoldMigrations.register(
    classLoader,                                  // 内部只存 WeakHashMap 弱键
    "com.example.PlayerRecord",                   // 类名字符串，不强持 Class<?>
    MigrationKey.of(fromSchemaHex, toSchemaHex),  // 精确全类 SchemaFingerprint 对
    (old, ctx) -> { ... }
);
// 可选显式注销：handle.close();
```

- 强约束：注册表禁止直接强持有目标业务 `Class<?>`；当 `classLoader` 被卸载时，对应迁移条目随弱键自动回收。
- 冲突裁决：同一 `(classLoader, fqcn, fromSchema, toSchema)` 同时命中多个迁移器（例如内联声明与编程式注册冲突）时，一律 **fail-closed 拒绝**并 `warn`，不做隐式优先级猜测。

### 3.3 核心值对象契约

- **`OldStateSnapshot`（只读不可变视图）**：
  - 只暴露声明在 `reads` 集合内的字段值（或旧 Schema 实例字段的浅只读视图），**绝不暴露目标对象自身引用 `this`**，防止用户在函数内直接改写运行中的旧对象。
  - 提供强类型访问器：`getInt` / `getLong` / `getFloat` / `getDouble` / `getBoolean` / `getByte` / `getShort` / `getChar` / `getRef(name, expectedType)`；读取未声明字段或类型不匹配立即抛 `IllegalArgumentException`（按失败隔离处理）。
  - 对于引用类型字段（`MIG-X11`）：默认提供**浅快照引用**并禁止快照采集过程做无界深拷贝；若启用受控集合视图，必须经 `IdentityHashMap` 访问集防循环引用并受元素数上限约束。
- **`MigrationContext`**：
  - 只读元数据：`className()`、`fromSchema()`、`toSchema()`、`instanceIndex()`、`totalInstances()`、`remainingNanos()`、`sharedState()`。
  - 不暴露 `Instrumentation`、不提供触发热更或直接写字段的能力。
- **`MigrationResult`（声明式写入计划）**：
  - 不可变字段写入映射；每个条目绑定 `(fieldName, primitiveKind / value)`。
  - 提交前 `V1` 集中校验：字段必须属于 `writes` 允许集、目标字段存在、基本类型描述符精确匹配（不做隐式窄化或自动拆箱 null）、引用类型满足 `fieldType.isInstance(value)`（`MIG-X10`）。
  - 写入底层：`float`/`double` 一律走 raw-bits 条件 CAS（`compareAndSetInt`/`compareAndSetLong`），遵守 Remold 编码规则。

---

## 4. 两阶段事务协议（修正版：Stage A 先行，封死漏补窗口）

原草案将「`P1` 捕获旧状态快照」放在「`T1` Stage A」之前，会在 `P1 → Stage A` 窗口内制造**物理漏补**（窗口内新 `new` 的实例仍走旧 V1 构造器，既不在快照里也无新初值，见 [`05-jvmti-heap.md`](05-jvmti-heap.md) 风险 6 边界）。

本规格将时序修正为 **Stage A 先行**，利用 `StageASkeleton.buildWithLiveConstructors`（[`04-target-design.md`](04-target-design.md) §1）的两项既有物理保证：
1. Stage A 字段表为 **旧 ∪ 新并集**，被重命名/拆分/合并的旧字段在 Stage B 期间依然完整留在堆对象内存布局中；
2. Stage A 构造器跑 **新 V2 体**、其余既有方法跑 **旧 V1 体**，因此 Stage A 之后新建的实例出生即带 V2 初值，且旧方法体在编译期不认识新字段、绝不发生读穿。

```mermaid
flowchart TD
    S0{"Stage 0: 安全门与布局门全通过?\n(含删旧字段时 WAIVE_NO_READERS)"} -->|否| R0["Tier 3 安全拒绝"]
    S0 -->|是| S1{"自动切片 / T4 可覆盖?"}
    S1 -->|是| A1["走现有 InitFix 自动/T4 路径"]
    S1 -->|否| S2{"存在唯一精确匹配的\nMigrationBinding?"}
    S2 -->|否| R0
    S2 -->|是| S3{"静态校验通过?\n(签名/可链接/无环/无目标冲突)"}
    S3 -->|否| R0
    S3 -->|是| TA["Stage A: 安装旧∪新骨架\n(V2 构造器生效, 旧方法休眠新字段)"]
    TA -->|重定义失败| R1["不变量 5 注销上下文并中止"]
    TA -->|成功| B0{"不变量 1: shouldBeInitialized?\n或预算/实例数超限?"}
    B0 -->|未初始化| SKIP["跳过修补, 直通 Stage C"]
    B0 -->|超限| ABORTA["中止于 Stage A\n(不提交 Stage C, 提示重启)"]
    B0 -->|可迁移| B1["Stage B-1: 线性堆枚举\n(LibTool.getInstances / Batch)"]
    B1 --> B2["Stage B-2: 识别存量实例 vs 窗口实例\n逐实例构造 OldStateSnapshot"]
    B2 --> B3["Stage B-3: 受控沙箱执行 MigrationFunction\n(超时/预算/防递归热更) -> MigrationResult"]
    B3 --> V1{"Stage B-4: V1 全量校验通过?\n(字段/类型/异常/超时均零失败)"}
    V1 -->|否| ABORTA
    V1 -->|是| B5["Stage B-5: 乐观源字段重校验\n+ 条件 CAS 提交 (float/double raw-bits)"]
    B5 --> V2{"Stage B-6: 提交完整性通过?"}
    V2 -->|否| ABORTA
    V2 -->|是| TC["Stage C: 提交严格 V2 字节码\n(收敛删除旧字段 + 激活新方法 + JIT deopt)"]
    SKIP --> TC
```

### 4.1 存量实例 vs Stage A 窗口新建实例的区分协议

因为堆枚举在 Stage A **之后**执行，`LibTool.getInstances` 返回的集合包含两类对象：
- **存量实例（Pre-existing）**：在 Stage A 之前由 V1 构造器创建，旧字段有业务值，新增字段为类型零值/null；
- **窗口实例（Window-created）**：在 Stage A 之后由 V2 构造器创建，新增字段已由 V2 构造器初始化完成，且已删除的旧字段（如有）未被 V2 构造器写入。

区分与防覆写规则如下（由高到低）：
1. **默认零值条件 CAS（`KIND_CONDITIONAL`）**：对纯新增字段且目标值非零的常见路径，提交阶段一律以类型零值作为期望值做 CAS；窗口实例已被 V2 构造器写入非零值，天然免覆写。
2. **显式代际区分（针对“重命名/拆分/合并”或“V2 构造器合法写入零值”的场景）**：
   - 仅靠字段是否等于 `0`/`null` 无法区分“V1 存量实例的未初始化零值”与“V2 窗口实例合法算出的 `0`”，也不能在 `rawTag` 本来就是 `null` 时单凭 `rawTag == null` 判定窗口实例。
   - 因此，当类进入 Custom Migration 路径时，**Stage A 骨架额外合成一个包私有 `byte` 标记字段 `$remold$migGen`（默认 `0`），并在 Stage A 的 V2 构造器根路径尾部写入 `1`**（沿用 `StageASkeleton` + 直线单指令注入，不改跳转与栈帧；**Stage C 字节码不含该字段，Stage C 提交时物理收敛掉**）：
     - `$remold$migGen == 0` ⇒ 确定为 Stage A 前的 **V1 存量实例**，纳入迁移；
     - `$remold$migGen == 1` ⇒ 确定为 Stage A 后由 V2 构造器初始化的 **窗口实例**，直接跳过，既不重复计算也绝不覆写！
   - 这一设计从结构上消除了一切“靠零值/旧字段非空猜实例来源”的歧义，且 Stage C 之后不留任何长期内存开销（`MIG-X13`）。

### 4.2 先计算、再验证、后提交与内存预算分档

为防止大堆场景下把全部快照和结果同时驻留堆内触发 OOM，同时守住小/中规模下的“失败即零写入”语义，采用**显式两档预算**：

| 档位 | 条件（默认可配置） | 执行策略 | 失败语义 |
|:--|:--|:--|:--|
| **严格预提交档（默认）** | `N <= BATCH_PRECOMPUTE_LIMIT`（默认 `4,096`）且估算快照字节 ≤ `MAX_SNAPSHOT_BYTES`（默认 `32 MiB`） | **全量完成 `B-2 → B-3 → V1`**，全部实例校验通过且零异常/零超时后，再进入 `B-5` 批量提交 | 任一实例计算异常、超时或 `V1` 校验失败 ⇒ **0 个实例被写入**，中止于 Stage A（`MIG-X04`/`MIG-X05`/`MIG-X10`） |
| **超限保护（默认 fail-closed）** | `N > BATCH_PRECOMPUTE_LIMIT` 或超过 `MAX_MIGRATION_INSTANCES`（默认 `65,536`） | **默认拒绝迁移并中止于 Stage A**，记录实例数与预算阈值 | 宁可安全拒绝，不静默把进程拖入 OOM |
| **显式分块流式档（opt-in）** | 用户显式配置 `chunked = true` 且 `N <= MAX_MIGRATION_INSTANCES` | 按固定 chunk（如 `1,024`）逐块完成「快照 → 计算 → 校验 → 提交」，每块结束后立即释放中间对象 | **丧失跨块全或无语义**；单块内先算后验，跨块采用逐实例失败隔离 + 错误配额熔断（`MAX_MIGRATION_FAILURES = 8`），并在 `PatchReport` 显式标明 `PARTIAL_COMMIT` |

### 4.3 硬约束的执行落点（8 项约束逐条闭环）

| 约束 | 强制执行机制 |
|:--|:--|
| **确定性 / 可重复验证** | 由契约声明与 `MIG-X06` 幂等回归验证；同一轮次不重复提交同一实例，V2→V3 指纹变更后 V1→V2 迁移器不再命中 |
| **超时限制** | 总超时（默认 `5,000 ms`）+ 单实例软预算（默认 `50 ms`）；`MigrationFunction` 在受控工作线程执行，超时触发取消/中断并按中止协议收束（`MIG-X09`），热更主线程永不永久卡死 |
| **资源预算** | 实例上限、预计算上限与快照字节预算三道硬闸；超限默认 fail-closed |
| **禁止递归热更** | 进入 Stage B 前置位 `ThreadLocal<Boolean> IN_CUSTOM_MIGRATION` 与全局热更重入哨兵；迁移线程内任何触发 `RemoldAgent.processChanges` / `redefineDynamic` 的调用立即抛 `IllegalStateException("Recursive hot-swap inside Custom Migration is forbidden")` 并阻断 |
| **禁止直接修改旧对象** | `OldStateSnapshot` 不暴露 `this`；只读字段值按值/受限引用传递 |
| **类型与字段严格校验** | `V1` 阶段逐项核对 `writes` 白名单、字段存在性与精确描述符，任何不匹配即拒绝（`MIG-X10`） |
| **逐实例状态与零台账污染** | 记录成功数、跳过窗口实例数、并发冲突跳过数与失败样本（仅类名/字段名/异常类名与摘要，不存对象引用）；**运行期业务异常/超时不写入 `FieldLedger`**（与 [`09-hotswapinit-design.md`](09-hotswapinit-design.md) §4 一致，防止后续每轮热更无限重试坏函数） |
| **Stage C 失败一致性** | Stage C 失败时严格沿用 `TwoPhaseCoordinator` 既有语义：保持基线指向 Stage A，记 `ROLLED-BACK-A` 并提示重启，不做非法回退（`MIG-X12`，经 `StageCSeam` 故障注入验证） |

---

## 5. 并发一致性模型（`MIG-X07` 诚实边界与乐观重校验）

在 JVM 不挂起全部业务线程的前提下，**没有任何机制能让包含任意 Java 代码的 `P1 → P2 → T2` 成为硬件级原子事务**（实测见 [`16-follow-references-probe-results.md`](16-follow-references-probe-results.md) §3）。因此本规格不承诺“零并发修改”，而是给出可验证、可降级的**乐观并发协议**：

1. **源字段二次校验（Optimistic Re-Verify）**：
   - 在 `B-5` 对单个实例执行 `MigrationResult` 写入前，重新读取 `reads` 集合内的源字段当前值 $S_{now}$，并与 `OldStateSnapshot` 记录的 $S_{before}$ 按值（基本类型按 raw bits，引用类型按 `==`）逐项比对：
     - **$S_{now} == S_{before}$**：执行目标字段条件 CAS 写入；
     - **$S_{now} \ne S_{before}$**（检测到业务线程在计算期间并发修改了源字段）：放弃本次过期 `MigrationResult`，在单实例重试预算（默认 `maxRetries = 2`）内重拍该实例快照并重算；
     - **重试预算耗尽**：**绝不写入过期结果**，将该实例记入 `CONFLICT_SKIPPED` 并在 `PatchReport` 中显式告警（默认策略下，存在未收敛冲突时中止进入 Stage C；或按用户显式策略隔离该实例）。
2. **诚实的物理残余窗口**：
   - Re-Verify 到最终 CAS 之间仍存在纳秒级多字非原子缝隙（JVM 缺乏跨多字段的多字 CAS）；对于强不变量高频并发写场景，开发者应避开写入峰值热更，或依赖业务侧既有版本戳字段参与 `reads` 校验。该边界必须在公开 API Javadoc 与诊断报告中明文披露。

---

## 6. 分阶段能力边界

| 能力项 | 阶段定位 | 关键前置与边界说明 |
|:--|:--|:--|
| 新增实例字段的复杂业务初值 | **阶段二（MVP）** | 复用 Stage A 骨架 + `Iterate/Batch` + `Unsafe` + `$remold$migGen` 窗口区分 + 乐观重校验 |
| 多字段联合推导 | **阶段二（MVP）** | 基于 `OldStateSnapshot` 声明式 `reads` 集合 |
| 批次级共享准备（`@RemoldMigrationPrepare`） | **阶段二（MVP）** | 每轮评估 1 次，防百万级重复 IO/查表 |
| 字段重命名 / 拆分 / 合并 | **阶段三（结构扩展）** | 依托 Stage A 临时保留旧字段；**严格前置 `RemovedMemberReaders` 判定 `WAIVE_NO_READERS`**，绝不绕过删除门 |
| 受控集合类型转换 | **阶段三（谨慎扩展）** | 仅限新集合构造与赋值，强制元素数预算与 `IdentityHashMap` 防环，不做跨外部持有者的就地改写 |
| 静态字段全局迁移 | **独立设计** | 生命周期、`<clinit>` 并发与失败影响面与实例字段不同，另行立项 |
| 整个对象图重构 | **明确不纳入** | 并发与所有权边界在热更场景下不可闭环 |
| 跨对象引用重建 / 对象替换 | **永不纳入** | 实测证明 `FollowReferences` 无法覆盖 `STACK_LOCAL`/Monitor/JNI Root，必然导致身份分裂与锁破坏 |
| 绕过 Enum / Layout / Shadow 门 | **永不允许** | 安全底线，任何迁移器无权豁免 |

---

## 7. 验证规格：`MigrationFunctionOracle`（`MIG-X01` ~ `MIG-X15`）

建立独立验证 Oracle（纯 JVM 契约套件 + 真实 JBR 两阶段探针），每条用例必须满足前置基线、终局状态断言与去触发/无关输入对照：

| 编号 | 验证场景 | 核心硬判据 |
|:--|:--|:--|
| `MIG-X01` | 静态分析失败且无匹配迁移器 | Tier 3 安全拒绝（fail-closed），不写零值外任何值 |
| `MIG-X02` | 匹配迁移器执行新增字段多字段推导 | 全部存量实例在 Stage C 后观测到精确业务终局值 |
| `MIG-X03` | Schema Fingerprint 不匹配（如 V3 误套 V1→V2） | Stage 0 直接拒绝，迁移函数调用次数 == 0 |
| `MIG-X04` | 严格预提交档内某实例迁移函数抛异常 | **0 个实例被写入**，中止于 Stage A；不写入 `FieldLedger` |
| `MIG-X05` | 显式分块档内单个实例失败 / 超配额 | 失败实例被隔离不写入，超配额熔断，`PatchReport` 标明 `PARTIAL_COMMIT` |
| `MIG-X06` | 同一版本重复触发热更 / V2→V3 只改方法体 | 幂等不重复错写；方法体热更指纹不变且不再次触发 V1→V2 迁移 |
| `MIG-X07` | 迁移期间业务线程持续并发修改源字段 | 乐观 Re-Verify 捕获漂移并重试；持续冲突时触发 `CONFLICT_SKIPPED` 而非静默写脏值 |
| `MIG-X08` | 连续多轮演进 `V1 → V2 → V3`（含重命名/拆分） | 精确指纹链衔接正确，Stage C 逐轮收敛掉旧字段 |
| `MIG-X09` | 迁移函数死循环或超过单次/总超时预算 | 超时拦截并安全中止于 Stage A，热更线程不卡死 |
| `MIG-X10` | `MigrationResult` 含未知字段或类型不兼容（含 null 赋基本类型） | `V1` 提交前拦截拒绝，0 写入 |
| `MIG-X11` | 共享引用与循环引用（自引用 / 互引用环） | 快照采集与计算不死循环、对象身份 `==` 保持一致 |
| `MIG-X12` | 迁移写入后 Stage C 被拒（经 `StageCSeam` 注入） | 符合 `TwoPhaseCoordinator` 既有 `ROLLED-BACK-A` 契约，不破坏旧方法与运行时基线 |
| `MIG-X13` | Stage A 生效后、Stage B 枚举前并发新建窗口实例 | `$remold$migGen == 1` 窗口实例保留 V2 构造器原值（即使目标值为合法 `0`/`null`），存量实例无漏补 |
| `MIG-X14` | 重命名/拆分旧字段但批次外存在读者或 `NOT_SCANNED` | `RemovedMemberReaders` 优先硬拒绝，迁移函数不被调用 |
| `MIG-X15` | 迁移函数内部递归触发热更 + 业务 `ClassLoader` 卸载 | 递归热更被哨兵阻断；卸载业务 `ClassLoader` 后弱键注册表与 `PatchReport` 均无残留强引用（GC 可回收） |
| `MIG-X16` | 字段合并 `float x, y -> Point p`（含 `-0.0f`/`NaN` 与真实 `RemovedMemberReaders`） | 无读者时合并并收敛旧字段，有读者时硬拒绝；并发漂移触发乐观重试 |
| `CM-X21` | Stage B 写入目标字段后、写入 `+migGen` 前抛异常 | 三态标记保持负值 `IN_PROGRESS`；非幂等恢复 `ABORTED_PARTIAL_TAINT` 拒绝重复执行，幂等恢复保持单次效果不叠加 |
| `CM-X22` | 写入 `migGen` 写序不变量：两目标字段之间抛异常 | 严禁在目标字段全部写完前写入 `+migGen`；恢复必须补齐缺失目标字段（0 漏迁移） |
| `CM-X23` | R1 部分成功后，R2 使用不同迁移函数 | 默认 `STRICT_SAME_PLAN` 拒绝（`REJECTED_RECOVERY_PLAN_DRIFT`）；显式 `RESUME_PARTIAL` 跳过 `+G1` 实例、仅迁未完成实例 |
| `CM-X24` | R1 失败后 R2 直接切换目标 `V2 -> V3` | 0 提交且 0 窗口实例时允许直切；已有部分提交或 V2 窗口实例时拒绝（`REJECTED_RECOVERY_PLAN_DRIFT`） |
| `CM-X25` | 构造器中阻塞并跨越 Stage A / B / C 全程 | 构造器 `super()` 后即刻写入 `+roundGenId`，Stage B 跳过半初始化实例，Stage C 后构造器正常收尾 |
| `CM-X26` | Stage B 后期获取外部 `Field` 句柄，随后 Stage C 压缩布局 | `MigrationReport.layoutShiftedAtStageC()` 明确告警偏移漂移；反射缓存驱逐不等于外部已逃逸 `Field` 句柄失效 |
| `CM-X27` | 跨定义加载器同名冲突前置拦截、卸载 `loaderB`、新建 `loaderC` 加载同名类 | 前置门禁覆盖目标类及其全部已加载子类（`REJECTED_CROSS_LOADER_CONFLICT`），避免 `Dictionary` 污染与残留 |
| `CM-X28` | Stage C 遭遇 `InternalError` 后请求重定义无关类 | 立即触发全局熔断（`FATAL_JVM_INTERNAL`），后续任何无关类迁移均以 `REJECTED_GLOBAL_CIRCUIT_OPEN` 拒于门外（0 次 `redefineClasses`） |
| `CM-X29` | 已计算 `identityHashCode` 且持有竞争态 `synchronized` monitor 时迁移 | 迁移前后对象头哈希、锁互斥与迁移字段全部保持一致 |
| `CM-X30` | 旧方法（obsolete V1）栈帧阻塞直至 Stage C 完成 | 恢复后访问保留字段正常，访问被 Stage C 删除的旧字段清晰抛 `NoSuchFieldError`，无 VM 崩溃 |
| `CM-X31` | 父子类使用不同迁移世代且其中一个失败 | 合成标记按类隔离命名（`$remold$migGen$<8-hex>`），互不遮蔽、互不串扰 |
| `CM-X32` | Stage B/C 堆提交成功但报告/台账提交钩子抛异常 | 返回 `ABORTED_REPORT_COMMIT` 并如实保留真实 `migratedCount` 与 `stageA/stageC` 标志，严禁谎报 0 迁移 |

---

## 8. 失败分级、全局熔断与 Runtime 安全边界

### 8.1 严格失败分类与后续行为

| 失败类型 | `FailureSeverity` | `MigrationReport.Status` | 后续行为 |
|:--|:--|:--|:--|
| 用户迁移函数抛异常（严格/分块） | `RECOVERABLE` | `ABORTED_EXECUTION` / `ABORTED_PARTIAL_TAINT` | 允许按迁移协议与 `RecoveryPolicy` 恢复 |
| 达到 `maxFailuresPerRound` | `RECOVERABLE` | `ABORTED_EXECUTION` | 保留 Stage A 与会话台账，允许恢复 |
| `LayoutGate` / 读者门 / 跨加载器前置冲突拒绝 | `SAFE_REJECT` | `REJECTED_SAFETY_GATE` / `REJECTED_CROSS_LOADER_CONFLICT` / `REJECTED_RECOVERY_PLAN_DRIFT` | 零副作用安全拒绝（不触碰 `redefineClasses`） |
| 可确认未修改 JVM 状态的重定义拒绝 | `RECOVERABLE` | `ABORTED_STAGE_A` / `ABORTED_STAGE_C` | 按失败协议处理（先确认无 `Dictionary` 污染） |
| 已知危险路径上的 `JVMTI_ERROR_INTERNAL`（`InternalError`） | `FATAL_GLOBAL_TRIP` | `FATAL_JVM_INTERNAL` | **全局热更新熔断**（`HotSwapCircuitBreaker`），后续一切迁移返回 `REJECTED_GLOBAL_CIRCUIT_OPEN`，要求重启 JVM |
| 已检测到 `SystemDictionary` 污染 | `FATAL_GLOBAL_TRIP` | `FATAL_DICTIONARY_POISONED` | **全局热更新熔断**，要求重启 JVM |
| 堆提交成功但报告/台账钩子失败 | `RECOVERABLE` | `ABORTED_REPORT_COMMIT` | 保留真实 `migratedCount` 与 Stage 标志供上层对账 |

### 8.2 三态实例提交协议与每类隔离世代标记

- **每类隔离标记字段**：Stage A 合成标记字段按类内部名隔离为 `$remold$migGen$<8-hex>`（`int`），消除父子类同时处于 Stage A 时的字段遮蔽（`CM-X31`）。
- **严格三态写序**：`0`（未迁移）→ CAS 写入 `-roundGenId`（`IN_PROGRESS`）→ 零值条件 CAS 写入全部目标字段 → 最后 `putIntVolatile(+roundGenId)`（`COMPLETED`）。严禁在目标字段全部写完前写入 `+roundGenId`（`CM-X22`）；恢复阶段对负值脏态（`migGen < 0`），非幂等配置（`idempotent=false`）一律 `ABORTED_PARTIAL_TAINT` 拒跑（`CM-X21`）。

### 8.3 前置跨定义加载器同名冲突门禁与反射句柄边界

- **前置门禁覆盖子类闭包**：在受影响的 JBR DCEVM 运行时上，结构性重定义前必须通过 `CrossLoaderConflictGate` 扫描 `{targetClass} ∪ loadedSubclasses(targetClass)`；若闭包内任意类与其他定义 `ClassLoader` 中的同名类冲突，必须在 Stage A 前直接拒绝（`REJECTED_CROSS_LOADER_CONFLICT`），不能留待后续重定义失败再熔断。
- **反射缓存驱逐不等于外部 `Field` 句柄失效（`CM-X26`）**：`ReflectionCacheManager` 驱逐仅清理 JDK 内部 `Class.reflectionData` 缓存，无法令外部库在 V1 或 Stage A 期间已获取并长期缓存的 `java.lang.reflect.Field` 对象失效。当 Stage C 删除旧字段并压缩布局后，复用的旧 `Field` 句柄可能指向过时偏移。集成层须通过 `layoutShiftedAtStageC()` 上报布局漂移告警，并禁止在契约中承诺外部持久化 `Field` 跨 Stage C 压缩布局有效。
- **上游 JBR 风险边界**（关联上游跟踪，不作为 Remold 内部行为假设）：
  - `JBR-9548`：enhanced redefinition 在 safepoint 外更新 `SystemDictionary` 相关问题；
  - `JBR-10785`：Compact Object Headers（`-XX:+UseCompactObjectHeaders`）下已计算 `identityHashCode` 等实例可能残留旧类版本；
  - `JBR-10786`：enhanced redefinition 后 MDO profiling 数据残留旧类导致 C2 崩溃风险；
  - `JBR-10900`：并发 enhanced redefinition 引发常量池崩溃或错误结果风险（Remold 必须单飞串行执行 enhanced redefinition）。

---

## 9. 分步演进顺序

演进按三阶段串行推进（具体状态与排期见 [`docs/status.md`](../status.md) §4.1）：

1. **阶段一：Migration API & Fingerprint Design**：冻结 `SchemaFingerprint` 规范、`@RemoldMigration` / `RemoldMigrations` 公开契约（`api` 模块）、`OldStateSnapshot` / `MigrationResult` 不可变协议与弱键注册表，不改生产热更行为。
2. **阶段二：Custom Migration MVP（新增实例字段）**：接入 `StageASkeleton`（含 `$remold$migGen` 临时标记与 Stage C 收敛）、`LibTool.getInstancesBatch` + `Unsafe` 快照、严格预提交档、超时/预算/防递归护栏、乐观 Re-Verify 与 `MigrationFunctionOracle`（`MIG-X01`~`MIG-X13`、`MIG-X15`）。
3. **阶段三：结构性数据转换扩展**：在 MVP 稳定后，接入 `RemovedMemberReaders` 的 `WAIVE_NO_READERS` 联动门禁，开放字段重命名、拆分、合并与受控集合转换（补齐 `MIG-X08` 结构链与 `MIG-X14` 读者阻断回归），并另行起草静态字段全局迁移规格。
