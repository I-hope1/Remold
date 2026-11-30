# Remold 对抗测试体系 · 四类 Oracle 契约（Value / Identity / Behavior / Runtime）

> **文档类型**：审计记录（把既有实测读数与源码口径固化成对抗用例的判定契约；实现状态以 [`docs/status.md`](../status.md) 为准）

本文件是批次 A 的第 2 份交付物，也是批次 C/D 的**施工图**：每条对抗用例都要落到下面四类 Oracle 之一，
且必须配齐两种负对照（B2）。覆盖现状见 [`00-coverage-map.md`](00-coverage-map.md)，缺口见
[`02-gap-backlog.md`](02-gap-backlog.md)。

**口径纪律**：
- 本文所有「机制事实」都标注了**证据**（源码行 / 探针断言 / 实测文档）；未标注者为**推断**，不得当断言用。
- 判定只认业务可观测终局：值 / 引用身份 / 行为返回 / 运行时一致性。代理信号（`assertDoesNotThrow`、日志行、
  计数器、`PatchReport.status`、调用成功）**一律不算通过**（A2）。

---

## 1. 四类 Oracle 的定义与选用

| Oracle | 判什么 | 典型断言 | 禁止替代品 |
|:--|:--|:--|:--|
| **V** Value | 字段/静态槽的**值**在变更后是什么 | `assertEquals` 业务读方法返回值、实例方法 `toString()` | 反射元数据（`getDeclaredFields()` 偏移可能陈旧）、`PatchReport` 状态 |
| **I** Identity | **引用身份**与对象图拓扑 | `assertSame`、`getClass()==`、`values()[i]==E.A`、共享/循环图闭合 | `equals` 单独使用（可赋值类型下错对象也能 equals） |
| **B** Behavior | 调用**行为结果**（含分派、旧调用路径、lambda） | 反射/虚调用返回业务值、异常类型与消息（`NoSuchMethodError` 等） | "调用没抛异常" |
| **R** Runtime | 运行时一致性（Class、反射、枚举缓存、台账、补丁状态） | `clazz` 同一性、`getDeclaredMethods` 内容、`values()` 内容、`FieldLedger` 条目 | 日志行、计数器 |

**选用顺序**：能用 V 就不用 R；能用 I 就不用 V（错对象常能通过值断言）；B 只在"调用路径"本身是被测对象时使用；
R 只判"没有更下游可观测面"的那一档（如台账状态、Class 身份、枚举缓存）。

---

## 2. 机制事实（写断言前必须核对；与本文冲突以源码/实测为准）

| # | 事实 | 证据 |
|:--|:--|:--|
| M1 | `redefineClasses` **不迁移存量对象的既有字段值**；新增实例字段在存量实例上是类型默认值，由 InitFix 补写新初值 | `docs/adversarial/00-program.md` §2.1；`core/src/remold/ref/InitFix.java` 的 T0/新增字段补丁路径 |
| M2 | **字段描述符变更**被 DCEVM 当作"删旧字段 + 加新字段"，新槽里留下什么**由已存储值的实际类决定**：可赋值 → 原对象保留；不可赋值或 null → 新槽为 `null`；基本类型/装箱变更 → 类型默认值 | `tests/src/FieldTypeMatrixProbe.java:48-55`（`same-class`/`subclass`/`new-interface` 保留；`unrelated` 清零）；结论复述见 `git show aee53ab` 提交说明 |
| M3 | InitFix 对新增/类型变更实例字段的补丁是**条件 CAS**：只有槽位仍等于类型默认值时才写入新初值；可赋值迁移值使 CAS 不命中 → 旧值保留 | `core/src/remold/ref/InitFix.java:3065-3095`（T0 段与"改字段描述符"注释）；`git show aee53ab`（回退无条件写） |
| M4 | `CHANGED_FIELD_TYPE` 的布局门判定顺序：读者扫描有命中 → REJECT；非静态且无存活实例 → WAIVE；**非静态且有存活实例 → WAIVE_REINIT（默认放行）**，除非初值不可提取 → REJECT；**静态类型变更 → REJECT** | `core/src/remold/LayoutDecisionEngine.java:276-320`；`tests/src/LayoutGateWiringTest.java:76-84`、`:265-272`、`:489` |
| M5 | 初值**不可提取**（record 组件、构造器参数自赋值 / `this$0` 形态）→ 默认拒绝；`@RemoldReinit` 显式标注时也拒绝 | `LayoutDecisionEngine.java:290-320`；`tests/src/remold/RecordAndReinitExtractabilityGateTest.java:133-184` |
| M6 | 字段删除：扫描未完成 → REJECT；有批次外读者 → REJECT；无读者 → `WAIVE_NO_READERS`；`ConstantValue` 编译期常量放行；合法回退（同静态性父类/接口字段）不算读者 | `LayoutDecisionEngine.java:323-349`；`tests/src/RemovedMemberReadersTest.java:52-54`；`AGENTS.md` §1 |
| M7 | 方法删除只阻断 `NoSuchMethodError` / `AbstractMethodError`，合法回退祖先实现放行；扫描未完成一律拒绝 | `LayoutDecisionEngine.java:200-213`；`RemovedMemberReadersTest`（JVMS 5.4.6 档） |
| M8 | `<clinit>` 不重跑；枚举常量集合变更一律拒绝（`ENUM_CONSTANT_SET_CHANGED`），顺序变更一律拒绝（`CHANGED_ENUM_ORDER`） | `LayoutDecisionEngine.java:228-258`；`tests/src/remold/EnumSwitchReorderGateTest.java:86-87`、`:136-138`；`docs/runtime/04-enum-constant-append-infeasibility.md` |
| M9 | 两阶段（StageA → patch → StageC）只为**并发可见性/去优化屏障**服务；单类无存活实例时旁路 | `core/src/remold/ref/InitFix.java:1856-1898`；`tests/src/TwoPhaseProbe.java:400-435` |

> **M2/M3 的语义张力（写用例时必须显式选择口径）**：`8263b13` 的 `[LAYOUT-REINIT]` 文案声称存量实例
> "will be reset from the new constructor initializer (old values are not migrated)"，而 M2/M3 说明**可赋值**旧值会被保留。
> 两者不可能同时为真。批次 C 的第一件事就是复跑 `fieldTypeMatrixProbe` / `typeChangedFieldResetProbe` 判定哪条成立，
> 然后把这里固化成唯一口径；在此之前，任何依赖该口径的断言都要在注释里写明"以本次实测为准"。

---

## 3. Value Oracle：哪些值允许变、必须保持

### 3.1 允许变化（按变更形态给出**期望终局**）

| 变更形态 | 存量实例 | 新实例 | 断言口径 | 证据 |
|:--|:--|:--|:--|:--|
| 新增实例字段（有初值） | = 新构造器初值（不是类型默认值） | = 新构造器初值 | V（业务方法读） | `AddFieldReloadProbe.java:82` |
| 新增实例字段（无初值/显式 0/null） | = 类型默认值（T0 零值等价，不生成补丁） | 同 | V | `InitFix.java:3065-3078` |
| 新增静态字段 | = 新 `<clinit>` 初值；`ConstantValue` 走常量 | — | V + R（`GETSTATIC` 反射读数仅作辅助） | `CrossClassInitFixProbe.java:58-60` |
| 字段类型变更（**不可赋值/基本类型/装箱**） | = 新构造器初值；若初值不可提取则**整轮拒绝**（M5） | 新构造器初值 | V + I（不得残留旧类型对象） | `FieldTypeMatrixProbe.java:150-170`；M5 |
| 字段类型变更（**可赋值**） | **按 M2/M3：旧对象保留**（待批次 C 复跑确认；若确认"重置"，则改为新初值） | 新构造器初值 | V + I | `TypeChangedFieldResetProbe.java:192`；`aee53ab` |
| 静态字段类型变更 | 拒绝（旧版本继续跑） | — | V（旧值不变）+ B（可继续调用） | `LayoutGateWiringTest.java:76-84` |
| `@RemoldReinit`（CONDITIONAL） | 运行期未改过的值 → 重置为新初值；改过的值 → 保留 | — | V（两态对照） | `InitFix.java` 条件 CAS 契约 |
| `@RemoldReinit(mode=OVERWRITE)` | 无条件写 | — | V | `AGENTS.md` §3 |
| 字段删除（无读者） | 旧值不可再通过代码读到；存量实例其余字段不变 | — | V（其余字段）+ R（台账） | M6 |
| 方法体变更 | — | — | B | `LiveDcevmTest.java:392-397` |
| 枚举常量集合/顺序变更 | **拒绝**：不得出现"热更成功但没生效" | — | B（`values()` 内容不变）+ R | M8 |

### 3.2 必须保持（回归基线）

1. **未变更字段的值**：包括运行期被业务改过的值（非 `OVERWRITE` 时不得被补丁打回初值）。
2. **未变更静态字段的值**：同一轮热更里，无关静态字段不得变化。
3. **集合内容**：`List`/`Map`/数组的元素值、顺序、大小（除非变更明确要求改）。
4. **对象图拓扑**：共享引用与循环引用不得被"复制一份"（见 §4）。
5. **实例身份**：存量实例是同一对象（`assertSame` 前后一致）。

### 3.3 Value 断言的反模式（现有证据里的真实教训）

| 反模式 | 为什么不行 | 现场 |
|:--|:--|:--|
| 断言 `PatchReport` 的 `FieldStatus.ACCEPTED` / `patchGenerated()` | 报告是"补丁计划"的代理信号，不证明值被写入（CAS 可能不命中） | `tests/src/FieldTypeChangeInitFixTest.java:101`（T02.9 因此只算 PARTIAL） |
| 用 `Class.getDeclaredFields()` 反射读值/偏移 | redefine 后该 API 的偏移可能仍是旧布局，得到"看起来没修"的假读数 | `ShadowFieldInitFixProbe.java:31-36`、`AnonFieldShapeProbe.java:22-24` 两个探针因此**刻意改走实例方法** |
| 用 `toString()` 断言时不固定顺序 | 多字段拼接顺序变化会误判 | 建议逐字段实例方法读数，或固定格式串 |

---

## 4. Identity Oracle：引用身份与对象图

### 4.1 必须保持的身份

| 对象 | 断言 | 为什么 |
|:--|:--|:--|
| 存量实例 | `assertSame(instanceBefore, instanceAfter)` | redefine 重布局对象，不得替换对象 |
| 字段指向的**共享**对象 | 两个持有者 `get()` 后 `assertSame(shared, shared2)` | 补丁写字段≠重建对象；若实现"重建对象再写回"就会破共享 |
| 循环引用 | `a.b.a == a`，且 `a.b` 不是 `a` 的副本 | 循环图被复制会导致无限/错误语义 |
| 集合元素身份 | `list.get(0) == expectedElement` | 元素值相等不等于身份保留 |
| 枚举常量 | `E.values()[0] == E.A` 且跨 redefine 同一 | 枚举缓存/`$VALUES` 不重建（M8） |
| `Class` 对象 | `clazz` 同一实例；`clazz.getClassLoader()` 不变 | 出现"影子 Class"意味着加载器/对齐走错 |
| 补丁写入的值 | 新初值对象按**每次构造**新建（如 `new ArrayList<>()`）时，两实例不得共享同一实例 | 共享初始化器对象是经典串味缺陷 |

### 4.2 可赋值类型下为什么必须用 I 而不是 V

类型变更（M2）时，旧对象可能恰好满足新类型（`Object → String` 且旧值是 `String`）。
此时 V 断言（`equals`）会**通过**，但语义是"错对象被当成新值" —— 这正是 `TypeChangedFieldResetProbe`
把旧值选成 `String` 的原因（其 javadoc 明说"比 ClassCastException 更难发现"）。
因此类型变更用例**必须同时**断言：`assertSame(oldObject, fieldAfter)`（保留）或 `assertNotSame(oldObject, fieldAfter)`
（重置），二者只能选一个作为该机制的口径，并在注释里点名依据。

### 4.3 对象图用例的最小形态（给批次 C）

1. 建 V1：`Host{ Child c1; Child c2; }`，`c1 == c2`（共享）；`Child{ Host back; }`，`back == host`（循环）。
2. 触发：新增一个字段 / 类型变更 / 多轮热更。
3. 断言：`host.c1 == host.c2`（共享未复制）、`host.c1.back == host`（循环未断）、
   `host.c2.back == host`、`assertSame(host, hostAfter)`。
4. 负对照：去触发（不 redefine）→ 断言本来就是真的（**必须**说明该对照为何不区分，改用"换无关输入"：
   改另一个无关字段的初值 → 上述身份断言仍真，但目标字段值必须不同）。

---

## 5. Behavior Oracle：行为、分派与旧调用路径

| 场景 | 终局断言 | 负对照 |
|:--|:--|:--|
| 方法体变更 | 旧实例调用返回**新**体结果（业务返回值） | 去触发（不 redefine）→ 返回旧值，断言必红 |
| 虚分派/override 变化 | 旧实例走新实现（`getClass()` 不变但行为变） | 换无关输入：改不被覆盖的私有方法体 → 断言不变 |
| 方法删除（无读者） | 其余调用正常；被删方法不再被调用 | — |
| 方法删除（悬挂读者） | 拒绝后旧版本可继续调用（B），且无 `NoSuchMethodError` | 去触发：不删除 → 仍可调用 |
| 抽象化/接口新增方法 | 旧实例调用旧方法仍走祖先实现（合法回退） | 换无关输入：新增无关默认方法 → 不抛 `AbstractMethodError` |
| 旧调用路径（lambda/indy） | 热更前创建的 lambda 继续按旧路径调用（或按契约抛 NSME） | `LambdaAlignTortureTest.java:75-77` 的"换 body"对照 |
| 旧栈帧 | 热更时仍在执行的旧栈帧跑完旧体；**新**调用走新体 | 无（时间窗难控，见 §7.3） |
| 枚举 `switch`/`EnumMap` | 集合/顺序变更被拒后，行为与热更前完全一致 | 去触发：不变更 → 本应一致（说明对照不区分，改用"变更后拒绝"作断言） |

**Behavior 的红线**：不得用"没有抛异常"当通过。删除方法后"调用成功"可能只是**分派转移到了祖先实现**
（静默错值），必须断言返回值。

---

## 6. Runtime-consistency Oracle

| 一致性面 | 断言 | 已知边界（不得断言"已刷新"） |
|:--|:--|:--|
| `Class` 身份/加载器 | `clazz` 同一、loader 同一 | 隐藏类路径（`Lookup.defineHiddenClass`）产生的类不在此列 |
| 成员级反射 | `getDeclaredMethods()` / 参数注解在 redefine 后读到新状态 | 成员级读数跨运行时不一致（标准 HotSpot 可能静默旧值）；类级 `Signature` **不检测**（`docs/offset/01-offset-and-reflection-cache.md:258-262`） |
| 枚举 | `values()` 长度/顺序/元素身份不变（集合变更被拒） | 追加常量不可闭环（M8） |
| `PatchReport` | 只含类名字符串 + 不可变枚举；不持 `Class`/`ClassLoader` | —（五条不变量之一） |
| `FieldLedger` | 未被补的字段必须在台账（原因含 `expired`/拒绝原因），不得"永久遗忘" | `tests/src/InitFixOracle.java:1955-1993`（TTL 过期 → 台账） |
| `PENDING` | 弱键 + TTL 清扫；不得持 `Class` 强引用 | 5 分钟 TTL，测试用 `setPendingTtlNanos(0)` 触发（`InitFixOracle.java:1957`） |
| 熔断 | 单字段 `BootstrapMethodError`（cause 非 LinkageError）只隔离该字段；其它 `LinkageError` 中止整类 | `AGENTS.md` §2 不变量 4 |
| 布局门台账 | 拒绝不写"半完成"状态；下轮同变更仍被拒（不刷屏） | `HotswapSkipSummaryTest.java:69-70` |

---

## 7. 负对照配方（B2，缺一不算覆盖）

### 7.1 去触发（negative trigger）

去掉触发动作，目标断言必须变红。模板：

```
基线断言：V1 下 field == A（前置基线确认，排除"原本即空"）
触发：redefine 到 V2
终局断言：field == B
去触发对照：同一夹具不调用 redefine（或调用 no-op redefine）→ 断言 field == A 必成立
```

**注意**：如果"去触发"后断言**本来**就成立（例如断言"旧值不变"），该对照**不区分**该用例，
必须在注释中写明原因，并改用 §7.2 的"换无关输入"。

### 7.2 换无关输入（irrelevant-input control）

换成同形态但语义无关的变更，目标断言必须不成立。模板：

```
触发：把"目标字段 X 的类型/初值"变更 → 断言 X 的终局
换无关输入：把"无关字段 Y 的初值"变更（形态相同、语义无关）
断言：X 的终局不变（证明断言确实绑在 X 上，而不是绑在"发生过一次热更"上）
```

**三种可直接抄的实例**：

| 目标 | 去触发 | 换无关输入 |
|:--|:--|:--|
| T02 类型变更终局 | 不 redefine → 旧值保留（若目标断言是"保留"，改用下格） | 改无关字段 `other` 初值 → 目标字段值不变 |
| T02 新增字段初值 | 不 redefine → 新字段不存在（`NoSuchFieldError`） | 新增另一个同类型字段 → 目标字段值只由自己的初值决定 |
| T03 并发读穿 | `two_phase=false` → 稳定读到 null/NPE（红基线） | 热更一个无关类 → reader 不观察到任何变化 |
| T10 恶意输入拒绝 | 送入合法字节 → 必须 redefine 成功 | 送入"结构合法但语义无关"的变更 → 拒绝路径不触发 |

### 7.3 时间窗约束（AGENTS.md §6 三要素之三）

状态转换与失效必须绑定 `[T0, T0+Δt]`：例如"补丁在 redefine 之后 Δt 内生效"要能区分**主动生效**与
"TTL 过期后碰巧为默认值"。并发用例要把 reader 的观察窗口显式记录（起止时间/迭代计数），
并禁止用"跑了一会儿没崩"作为证据。

---

## 8. 施工图：每条用例的必填字段（C/D 直接抄）

```
用例 ID：        T0x.y（对应覆盖矩阵行）
变更形态：      （新增 / 类型变更 / 删除 / 方法体 / 枚举 / 恶意输入 …）
机制门：        （LayoutGate 判定 / InitFix 通道 / 拒绝路径）
前置基线：      （触发前必须成立的断言，排除假阳性）
触发：          （redefine 序列、开关、JBR 路径）
✅ 终局断言：    V / I / B / R 四类里至少 1 类，写清期望值
去触发对照：    （去掉触发后哪条断言必红）
换无关输入：    （同形态无关变更后哪条断言不成立）
时间窗：        （T0、Δt、观察窗口）
环境：          纯 JVM / JBR 21 / JBR 25 / 需 enhanced
归属：          批次 B/C/D/E/F + 接线（check/e2e/CI/手动）
```

**验收口诀**：注释掉核心生效代码，这条断言会不会红？不会红的断言不是对抗断言。
现有 TEST 里已有一条正面样板：`LambdaAlignTortureTest.java:75-77` 用"换 body"证明断言绑在 body 身份上。

---

## 9. 与战役不变量的映射

| 不变量 | 本契约的落点 |
|:--|:--|
| A1（REJECT≠FAIL，拒绝无副作用） | §3.1 的"拒绝行"、§6 的台账/`PENDING`/熔断行；拒绝后必须跑一遍 V+B 断言证明旧版本可用 |
| A2（终局判定，禁代理信号） | §1 的"禁止替代品"列 + §3.3 反模式表 |
| A4（不破坏五条不变量与 1249 基线） | §6 的 `PatchReport` 解耦、`PENDING` 弱键、熔断行；新增用例不得改产品代码 |
| B1（类型变更存量实例终局） | §2 M2/M3、§3.1 类型变更三行、§4.2 的 `assertSame` 口径、§8 的必填字段 |

---

## 10. 明确不做（机制边界，勿写成缺陷）

- 枚举常量集合/顺序的运行期修复（已拒绝，M8）。
- 类级泛型签名刷新（不检测，`docs/offset/01-offset-and-reflection-cache.md:258-262`）。
- `Class.reflectionData` 反射入侵式刷新（JDK 12+ 屏蔽，`docs/offset/01-offset-and-reflection-cache.md:104-105`）。
- 同名遮蔽字段的父类槽位污染（上游 JBR 行为，`docs/runtime/05-jbr-dcevm-shadowed-field-slot-pollution.md`）。
- 无绑定方法引用的跨代身份（信息论边界，风险 31）。
- 已 JIT 折叠的 `static final` 读者在非 enhanced 运行时看到新值（fail-closed，风险 34）。
- `ConstantCallSite` 的 `setTarget`（JVMS 契约本身不允许，不能当缺陷）。

## 11. 语料/运行时校准契约（T10 拒绝语料）

对抗语料不是"随机器而变"的数据：**字节由 javac 决定，结论由判定运行时主号决定**。这条契约现在被记录成
可执行守卫，而不是留在散文里。

- **记录位置**：`tests/adversarial/reject/corpus/calibration.json`（与 payload 一起提交，`--verify` 不生成它，
  只读）。字段：`javacVersion` / `javacMajor` / `runtimeVersion` / `runtimeMajor`。
- **守卫语义**：`run.sh` 在编译夹具之前比较"当前 javac 主号 + 判定运行时主号"与记录值，
  **任一主号不符即失败**，消息点名两侧版本并指明两条出路（重新校准 / `--allow-runtime-drift`）；
  `build.sh` 在生成语料时以同一规则拒绝。
- **逃离阀**：`--allow-runtime-drift` 允许继续，但汇总行必须打出
  `calibration: DRIFT ACCEPTED ...`，把这次运行标记为**测量**而非对已提交基线的判定。
- **同主号不同构建**（21.0.13 vs 21.0.13.1）不算漂移：只打 `note:` 行，字节一致性仍由语料摘要检查决定。
- **重新校准是故意动作**：`--update-corpus` 重新生成 → 人工 review `corpus/` diff → 更新
  `calibration.json` → 与 payload 同一提交。
- **为什么只有四条进 PR 门**：分类表的其余 41 条是同一批检查点的数据扩充（runner + 数据表），不是新的失败
  原因。PR 门保留"每条一类独立失败原因"的最小集：指令流 0xCB、StackMapTable 结构、class major < 50，
  外加一条必须照常生效的负向对照。全量走 nightly / label 通道，两者共用同一份判定表。
