# T02 · 存量实例语义与对象图 Oracle（tests/adversarial/objectgraph）

> 文档类型：实测记录（本轮对抗测试战役探针；实现状态以 [`docs/status.md`](../../../docs/status.md) 为准）

本目录把「存量实例语义」与「对象图身份」落成**可执行、可复现、可归因**的真机探针：每个场景一个
独立 JVM，在真实 JBR（`-XX:+AllowEnhancedClassRedefinition`）上走**生产链路**——`ClassDiffUtil.diff`
→ `InitFix.transform` → `StageASkeleton` 阶段 A（`InitFix.requiresTwoPhase` 为真时）→ 真
`Instrumentation.redefineClasses` → `InitFix.afterRedefine` → 阶段 C；删除/枚举轮次的判决走生产纯函数
`RemoldAgent.decideLayout`。

判定只落在**业务可观测终局**：存量实例字段读回值、引用身份（`==`）、业务行为字符串、运行时一致性
（存活类的字段集合/字段描述符/枚举常量集合）。没有任何断言用「没抛异常」「有日志」「调用成功」当通过依据。

```bash
JBR_HOME=/opt/idea/jbr bash build.sh     # 从源码编译引擎 + 夹具 + 探针（无 Gradle、无网络）
JBR_HOME=/opt/idea/jbr bash run.sh       # 验收命令：12 场景 × 主跑 + 负对照
STRICT=1 bash run.sh                     # 产品修复后：已登记缺口一旦仍复现则整轮判失败
SEED=12345 bash run.sh                   # 复现指定种子的对象图形状
```

`run.sh` 的退出码：`pass/reject` 全绿且无 `defect` → 0；存在 `defect` → 0（缺口被如实复现并打印，
供战报登记）；`STRICT=1` 时 `defect` → 1；`fail/crash/control_bad` 任何一种 → 1。
每个场景的运行日志在 `b/logs/<scenario>-<control>.log`，`hs_err` 落在 `b/logs/hs_err_*.log`。

## 1. 判定等级与场景表（本机实测：JBR 21.0.8+9-1163.69 / Linux x86_64 / seed 20261129）

| 场景 | 判定 | 锁定的问题（来源） |
|:--|:--|:--|
| `typechange-prim` | PASS | 实例字段 `int -> long`：存量实例被重置为新构造器初值 `2L`，旧 `int` 不迁移；同批 3 实例各自保留未变字段值（无串味）；补丁前窗口读数为 `0`（旧值未被迁移进新槽） |
| `typechange-ref` | PASS | `Integer -> String`：两个存量实例（旧值 7/8）都变 `"v2"`，旧引用类型不残留、业务读不抛错、字段描述符变 String |
| `typechange-reset-matrix` | **DEFECT** | 文档契约「类型变更 → 存量实例重置为新初值」在三格中不成立（见 §2） |
| `typechange-unextractable` | REJECT | 初值不可提取时 `decideLayout` 一律 `REJECT`（含 `@RemoldReinit` 与非注解两条），拒绝后旧字段/旧值/旧行为完好、同字节重判可 `PASS`（可安全重试）；`raw` 对照证明若强行重定义，存量实例静默变成类型默认值 `0` |
| `addfield` | PASS | 新增实例字段：3 个存量实例都拿到新初值 `7`，补丁前窗口为 `0`（InitFix 之外没人写它），未变字段/运行期改值保留，反射与新建实例一致 |
| `delete-reject` | REJECT | 删除字段且**批次外有读者**：判决 `REJECT` 并点名 `legacy` 与 `probe.ReaderLegacy`、给出下一步；拒绝后字段/值/业务行为全部完好、同字节重判 `PASS`；`raw` 对照证明强行删掉后旧读者**响亮**抛 `NoSuchFieldError` |
| `delete-waive` | PASS | 删除字段且**批次外无读者**：`WAIVE_NO_READERS` → 真重定义后字段从存活类消失，存活字段值 77 保留，删除值 42 不再能从任何存活字段读到（无残留），旧读者（存活 API）与新建实例正常 |
| `delete-noreuse` | PASS | 同轮「删 `legacy` + 加无初值 `q`」：存量实例上 `q` 读到 `0` 而**不是**被删的 42 —— 废弃槽位不复用（补 [`docs/initfix/07-p05-probe-results.md`](../../../docs/initfix/07-p05-probe-results.md) §13 的手工读数缺口） |
| `graph-multiround` | PASS | 对象图（共享引用/环/数组元素/嵌套集合/多态引用/跨图引用，固定种子）V1→V2→V3：每轮后全部边的**实例身份**不变（`next/peer/link`、数组与 List 仍是同一对象、map 仍指向同一批实例）、环仍闭合、共享仍共享、V1 创建的老对象一直存活且可遍历；每轮新字段拿到初值、`gen` 每轮按新初值重置（`2` → `"v3"`） |
| `mixed-generation` | PASS | 同一 JVM 内 V1 创建与 V2 创建实例共存：各自语义正确（老实例 `gen=11` 保留 + 新字段 `7`；新实例 `gen=1` 构造函数默认 + `7`）、无串味、存活实例台账里老实例恰好出现一次（无重复迁移） |
| `shadow-attribution` | PASS | 继承遮蔽（`SLeaf.x` 遮 `SBase.x`）+ 子类新增字段：Remold 把新字段初值 `7` 写进存量实例；父槽读数被上游 relayout 污染这件事用**纯 JBR 对照**证明（`ATTRIB raw=300 remold=300` 三条全等），不计 Remold 缺陷 |
| `enum-reject-recover` | REJECT | 枚举常量集合变更被拒后**仍处于旧宇宙**：`values().length==2`、消费者仍读 `RED`、`valueOf("BLUE")` 抛 `IllegalArgumentException`、ordinal 不变；同一 JVM 的**下一轮普通热更仍能生效**（`epoch=3`，`flaghost-v2/RED`） |

`pass=8 reject=3 defect=1 fail=0 crash=0`（`b/logs/all.log`）。

## 2. 已登记缺口：类型变更后「可赋值旧引用被保留」（DEFECT，交批次 E 修）

**结论：三种可能中命中 (b)** —— 旧值与新描述符**可赋值**时，旧对象被保留；只有不可赋值时才落回默认值
再被 InitFix 重置。文档契约（本战役 `00-program.md` §2.2、`8263b13` 的 "existing instances will be reset
from the new constructor initializer"、以及 `AnnotationTransformer.java:388` 的 `[LAYOUT-REINIT]` 文案）
在可赋值三格里**不成立**。

三格同轮实测（同一 JVM、同一批 `redefineClasses`，`b/logs/typechange-reset-matrix-main.log`）：

| 格 | 变更 | 存量旧值 | 期望（文档） | 实测终局 |
|:--|:--|:--|:--|:--|
| 1 | `Object -> String` | `"runtime-assignable"`（String，可赋值） | `"v2-fresh"` | **`"runtime-assignable"`（保留旧值）** |
| 1b | `Object -> String` | `"v1-default"`（v1 初值本身） | `"v2-fresh"` | **`"v1-default"`（保留旧值）** |
| 2 | `Object -> String` | `Integer 41`（不可赋值） | `"v2-fresh"` | `"v2-fresh"` ✓ |
| 3 | `String -> Object` | `"runtime-reverse"`（可赋值） | `"v2-fresh"` | **`"runtime-reverse"`（保留旧值）** |

**已观测的机制（不是推断）**：

1. `raw` 对照（纯 `Instrumentation.redefineClasses`、无任何 Remold 参与）读数完全一致：可赋值旧值
   `"runtime-assignable"` / `"v1-default"` / `"runtime-reverse"` 仍在，不可赋值的 `Integer` 变 `null`。
   ⇒ **把旧引用搬进新槽是上游 JBR relayout 行为**，不是 Remold 搬的。
2. Remold 的补丁是**条件 CAS**（只在槽位仍是类型默认值时写，`InitFix.java:3484-3486`
   `conditionalFields = targetInstanceFields - forceWriteFields`），于是上游已搬值的格子全部命中
   `[WARN] Field init patch skipped N conditional write(s) ... (field already had a non-default value)
   ... use @RemoldReinit(OVERWRITE) to force overwrite`：本场景 `og.Slot` 跳过 2 次、`og.Slot2` 跳过 1 次。
3. 同轮的接口日志是 `[TYPE-CHANGED-FIELD] cls=og/Slot field=slot state=accepted reason=none` ——
   「accepted」与「存量实例没被重置」并存，正是 `A2`（判定必须落在业务终局、日志不得掩盖事实）要挡的形态。
4. 原始类型（`int -> long`）不受影响：窗口读数 `0`，终局 `2`（`typechange-prim`）——上游不为原始类型搬值。

**产品侧修法建议（本批次写域不含 core，交批次 E 单刷）**：
把 `diff.typeChangedFields` 从 `conditionalFields` 移入 `forceWriteFields`（或等价的
`KIND_FORCE` 通道）：类型变更的旧值在新描述符下**本就没有可保留的语义**，文档语义就是重置，
让它走条件 CAS 只会把"上游搬过来的旧对象"当成"用户改过的值"而跳过。若产品决定改为"保留旧值"，
则必须同步改 `docs/adversarial/00-program.md` §2.2、`CHANGELOG`/`8263b13` 文案与该 `[LAYOUT-REINIT]`
提示，并明确"可赋值保留 / 不可赋值清零"这条运行期语义——两种落法都必须让文档与堆一致。
**修好后本场景应变 PASS**，`STRICT=1 bash run.sh` 作为验收门禁。

## 3. 负对照（B2：缺对照的用例不计入覆盖）

每个场景都跑两种对照，`run.sh` 逐条判定：

- **去触发**（`no-trigger`）：同一份代码、同一批断言，只是不执行 `redefineClasses`/补丁/判决调用。
  断言必须变红（`run.sh` 要求非零退出），否则记 `no-trigger=GREEN-BAD` 并整轮失败。
  12/12 场景的 `no-trigger` 全部按要求变红。
- **换无关输入**（`irrelevant`）：同形态但语义无关的变更（只改方法体字节 / 或把"不可提取的类型变更"
  换成"可提取的类型变更"）。要求主断言**不成立**，同时必须先证明重定义真的发生了（业务字符串变化），
  否则"什么都没跑"也会让主断言不成立。12/12 场景 `irrelevant=held`。
- **反事实/上游基线**（`raw`）：把被安全门拒绝的那一轮强行重定义（`typechange-unextractable`、
  `delete-reject`），或完全绕开 Remold 只做 `Instrumentation.redefineClasses`
  （`typechange-reset-matrix`、`shadow-attribution`）。用来证明"拒绝是必要的"与"哪些现象属于上游"。

## 4. 与批次 A《Oracle 契约》对齐的口径

- **值/身份/行为/运行时一致性** 四类 Oracle 逐条落地：值 = 字段读回；身份 = `==`（实例、边、数组、
  集合、map）；行为 = 版本化业务字符串与多态分派；运行时一致性 = 存活类字段集合/描述符/枚举常量集合。
- **REJECT 不是 FAIL**：拒绝场景要求 (i) 判决动作与点名信息正确、(ii) 运行期零副作用
  （字段/值/行为仍在）、(iii) 同字节重判 `PASS`（可安全重试）。三者缺一即 FAIL。
- **不记上游为缺陷**：遮蔽父槽污染用 `raw` 对照做等式归因（`ATTRIB` 行），不等即 `ATTRIB-MISMATCH` 失败。
- **可复现**：随机图形固定 `seed`（默认 20261129，`SEED=<n>` 覆盖，每个 JVM 打印 `OBS ... .seed`），
  `run.sh` 用同一 seed 跑两遍并比较 `identity.v1` 签名，要求逐字相同（A3）。

## 5. 边界（未覆盖 / 不属本批次）

- 只跑 JBR 21.0.8（`/opt/idea/jbr`）；未覆盖 JBR 25、stock HotSpot（无增强重定义）、DCEVM 11。
- 读者 JIT 陈旧值（`Reader` 被 C2 内联后的可见性）属批次 D 的运行时缓存域：本探针刻意用
  **每次重新解析的反射读**做值 Oracle，避免与 JIT 缓存问题混在一起；`Reader` 只承担"批次外调用者仍能链接"。
- 删除字段的**读者扫描**输入由探针显式喂入（`RemovedMemberScan`，生产由 JVMTI 批扫描产出）；
  `build.sh` 用 `javap` 断言 `probe.ReaderLegacy` 确实引用 `og/Cursor.legacy`、`probe.Reader` 没有，
  保证喂进去的扫描结果是诚实的。删除的仅是字段（无方法删除：`removedMethods=false`）。
- 进程崩溃/JVM 级失败不做恢复断言（独立 JVM 已隔离，`hs_err` 会落到 `b/logs/`）。
- 本目录不注册 Gradle 任务、不改 `core`/`tests/build.gradle`（战役约定：`tests/build.gradle` 属批次 B）。
