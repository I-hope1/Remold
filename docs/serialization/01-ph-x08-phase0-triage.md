文档类型：实测记录（读数与机制状态以 [`docs/status.md`](../status.md) 为准）

> 读数与机制状态以 [`docs/status.md`](../status.md) 为准；本文只登记本轮实测的输入、读数与归因边界。
> 复现命令：`bash tests/adversarial/serialization-triage/run.sh --strict`（一个场景一个 JVM，raw/remold 双路）。

# PH-X08 Phase 0：`serialization-old-ois` 的 HAZARD 成因拆解

**结论（已观测）**：`serialization-old-ois` 的 HAZARD **不是 Remold 的缺陷**。同一个 HAZARD 在**不经过 Remold**
的裸 `Instrumentation.redefineClasses` 路上逐字复现（旧字段 `tag` 变 `null`、新字段读到垃圾），因此根因落在
**JDK 序列化层**：一条 `ObjectInputStream` **已经解析过该类描述符**之后，类的实例布局被重定义改动了，而流里
缓存的描述符/字段反射器仍按旧布局工作。Remold 只是触发重定义的那条路。

## 1. 实验设计

| 项 | 取值 |
|:--|:--|
| 夹具 | `so.Tick`：v1 `int id=1; String tag="t1"`，v2 追加 `int extra=100`，**固定 `serialVersionUID=1L`** |
| 负向夹具 | `so.NoUid`：同形态但**不写** `serialVersionUID`（加字段即改变计算出的 UID） |
| 无关类 | `so.Decoy`（只用于"换无关输入"对照） |
| 双路 | `raw` = 裸 `Instrumentation.redefineClasses`；`remold` = `ClassDiffUtil.diff → InitFix.transform → StageASkeleton.buildWithLiveConstructors → redefine → InitFix.afterRedefine → redefine`（产品同一条链路） |
| 隔离 | 每个（场景 × 路）一个独立 JVM；同一场景的两路用同一份 v1 字节、同一个 `Class` 对象（`class.identity_preserved=true` 已逐行记录） |
| 环境 | JBR 21.0.8+9-b1163.69（`-XX:+AllowEnhancedClassRedefinition`）；Linux aarch64 |
| Oracle | 反序列化出来的**对象字段值**（`id`/`tag`/`extra`）；`ObjectStreamClass.lookup`、字段偏移只作**辅证** |

## 2. 五场景 × 双路读数（seed 无关，逐次实测）

`second` = 热更后从**流中**读出的下一个对象；`fresh` = 同一 JVM 内、同一份 v1 字节、**新建** OIS 读同一段字节（对照）。
偏移列为辅证（`sun.misc.Unsafe.objectFieldOffset`，仅辅助）。

| 场景 | 路 | 偏移（热更前 → 后） | second.id | second.tag | second.extra | fresh（同 JVM 新流） | 判定 |
|:--|:--|:--|:--|:--|:--|:--|:--|
| SO-X01 热更后新建 OIS | raw / remold | `id@12,tag@16` → `id@12,tag@20,extra@16` | 1 | `t1` | **0** | – | EXPECTED_DEFAULT |
| SO-X02 先建 OIS 只吃流头 | raw / remold | 同上 | 1 | `t1` | **0** | – | EXPECTED_DEFAULT |
| **SO-X03 同一 OIS 先读第 1 个对象** | raw | 同上 | 1 | **null** | **-366681998** | `tag=t1, extra=0` | **HAZARD** |
| **SO-X03 同一 OIS 先读第 1 个对象** | remold | 同上 | 1 | **null** | **-367464346** | `tag=t1, extra=0` | **HAZARD** |
| SO-X04 热更前预热 `lookup/getFields` | raw / remold | 同上 | 1 | `t1` | **0** | – | EXPECTED_DEFAULT |
| SO-X05 热更后新对象新序列化 | raw / remold | （热更后才取）`id@12,tag@20,extra@16` | 1 | `t1` | **100** | – | INITIALIZER_VALUE |
| SO-X03 负向（无 `serialVersionUID`） | raw | 同上 | 1 | **null** | **-366655650** | **InvalidClassException** | **HAZARD** |
| SO-X03 负向（无 `serialVersionUID`） | remold | 同上 | 1 | **null** | **-367478675** | **InvalidClassException** | **HAZARD** |
| 去触发对照（不重定义） | raw / remold | `id@12,tag@16` → 不变 | 1 | `t1` | 不存在该字段 | `tag=t1` | NO-ADDED-FIELD |
| 换无关输入（只重定义 `Decoy`） | raw / remold | `id@12,tag@16` → 不变 | 1 | `t1` | 不存在该字段 | `tag=t1` | NO-ADDED-FIELD |

**同一个 HAZARD 在两路上的差异只有"垃圾值本身"**（`-366681998` vs `-367464346`，且每次运行都不同：本轮共观测到
`-366655650 / -366681902 / -366681998 / -367464346 / -367475707 / -367478675 / -367481902 / -367482014`），
**旧字段 `tag` 变 `null`、`extra` 读到垃圾这件事在两条路上完全一致**。

## 3. 机制（已观测的读数 + 明确的推断）

1. **偏移确实搬动了（已观测，辅证）**：v1 布局 `id@12, tag@16`；v2 追加的 `int extra` 落在**旧 `tag` 的槽位 16**，
   `tag` 被推到 20。也就是说"新增字段"在 VM 里不是简单追加，**它可能占用旧布局的空洞并挤走别的字段**。
2. **流里缓存的描述符仍按旧布局写（推断，与读数一致）**：stale 流读出的对象里 `id=1`（偏移 12 未变）正确，
   `tag=null`（按新布局在 20，从未被写入），`extra` 读到 `tag` 被写到偏移 16 的那 4 个字节。
   `String` 引用在压缩指针下正好是 4 字节，**与 `extra` 读到的可变垃圾值吻合**（每次 JVM 运行字符串地址不同）。
3. **JDK 的"按类"静态缓存其实刷新了（已观测，辅证）**：热更后 `ObjectStreamClass.lookup(Tick.class)` 报的是
   **新**字段表 `extra,id,tag` 与新 UID；同 JVM 内新建 OIS 读同一份字节得到完全正确的结果（`tag=t1, extra=0`）。
   所以 H2 的原始表述（"`localDescs` 未随重定义更新"）**不成立**——陈旧的是**每条流自己的**已解析描述符与
   字段反射器（H4 + H3 在流内的实例），不是 JVM 级共享缓存。
4. **`serialVersionUID` 校验也被绕过（已观测）**：无 UID 夹具热更后 UID 从 `7795457641961731432` 变为
   `-1422789170432299943`，**stale 流照读不误**；而同一 JVM 内新建的流对同一段字节**正确抛**
   `InvalidClassException: local class incompatible`。即 UID 比较用的是流里那份旧描述符的 UID。

## 4. 八问逐条（每问一句 + 读数）

1. **复现稳定吗**：稳定。`SERIAL_TRIAGE_REPEAT=2` 下 16 条读数（8 场景 × 2 路）**判定逐条一致**；不稳定的只有
   `extra` 的垃圾值本身（8 个不同整数），它本来就是堆上残留。
2. **旧 OIS 是必要条件吗**：不是"OIS 对象存在"，而是"**该流已解析过这个类的描述符**"。SO-X02（OIS 先建、只吃了
   流头、描述符未解析）→ `extra=0` 完全正常；SO-X03（先读过同类型对象、描述符已解析）→ HAZARD。
3. **新 OIS 也受影响吗**：不受。SO-X01（热更后新建）`extra=0`；SO-X04（热更前预热 `lookup/getFields` 后新建）
   `extra=0`；SO-X03 场景内同 JVM 新建流 `tag=t1/extra=0`。
4. **`ObjectStreamClass` 是否保持旧布局**：JVM 级 `lookup` **不保持**（热更后报新字段表）；保持旧布局的是
   **流内部**那份已解析的 ClassDesc 及其 FieldReflector（表现为按旧偏移 `tag→16` 写入）。
5. **与 JBR 本身有关吗**：与 "Remold" 无关（裸路上逐字复现）；与 **JBR 的增强重定义**有关只在于"普通 JDK 不允许
   加字段重定义，所以这种形态只能出现在 JBR 环境"——缺陷在 **JDK 序列化层**，不在 JBR 的 redefine 实现、也不在
   Remold 的 InitFix/两阶段。受影响运行时：本机 JBR 21.0.8 实测；**其它 JBR/JDK 版本未测**（见 §6 缺口）。
6. **InitFix 覆盖反序列化产物吗**：不覆盖。remold 路与 raw 路读数**逐字相同**（同 `tag=null`、同为垃圾 `extra`）；
   若补丁落到了反序列化产物上，remold 路的 `extra` 会读到 `100`（v2 初值）而不是垃圾。反序列化对象既不经过构造器
   （InitFix 的两个机制——存量实例 CAS 与"新构造器初始化新实例"——都不适用于它），也不在补丁时刻的实例集合里。
7. **新字段非确定性的来源**：VM 把 `int extra` 放进了旧 `tag` 的槽位（16），而流里的旧 FieldReflector 仍把
   `String tag` 写到偏移 16 —— `extra` 因此读到那 4 字节引用（压缩指针），值随对象地址变化；
   `tag` 在新偏移 20 从未被写入，读出 `null`。这不是随机数，是**布局搬动 + 陈旧反射器**的结果。
8. **支持契约该不该改**：该改，且**不是**把 HAZARD 降级。现有探针把归因写成 "a stale ObjectStreamClass … JDK-level
   silent corruption" 方向正确但**缺证据**（从未与裸路对比）；本批把证据补齐后，契约应写明：
   **热更前已解析过类描述符的 `ObjectInputStream`，在该类实例布局被改动后不得继续使用**；Remold 无法阻止
   （不经 Remold 也一样），因此这条只能作为显式边界，并由探针持续钉住。

## 5. 对 `serialization-old-ois` 现有判定的处理建议

- **保持 `HAZARD`（不降级、不改判 PASS）**。本批没有修任何生产代码，也没有扩大支持范围。
- 把它的 `attribution` 从"JDK-level silent corruption"细化为 §3 的机制描述（`tag→null` + `extra` 垃圾 +
  同 JVM 新流干净 + 无 UID 夹具下旧流不校验），并在 README 判定表里指向本文。
- **回归钉**：`run.sh --strict` 已把 `x03-same-ois` 的期望钉成 `HAZARD`、`x03-no-uid` 钉成 `HAZARD/INVALID_CLASS`。
  一旦未来 JBR 修好了这件事（读数为 `EXPECTED_DEFAULT`），strict 会**变红**并强制重新评估契约——这就是"一个失败
  原因一个测试"，不需要另外造一个断言"必须损坏"的用例。

## 6. 缺口与边界（如实登记）

1. **只测了 JBR 21.0.8 一个运行时**；JBR 17/25、DCEVM/TravaJDK 11 未测，不能把版本范围写成"全部 JBR"。
2. **只测了"新增字段"这一种形态**；删除字段、改字段类型、改继承链下流的行为**未测**（本批范围外）。
3. **没有覆盖 `Externalizable`、自定义 `readObject`、`readResolve`、对象图/循环引用**——按指示第一轮只跑直线形态。
4. **垃圾值的具体整数不可复现**（堆相关），可复现的是判定、`tag=null`、以及"新流干净"。
5. 偏移列是**辅证**（`sun.misc.Unsafe` 反射取值），不作为唯一 Oracle；判定只取反序列化对象的字段值。
6. **未验证**：Remold 是否可能在 `afterRedefine` 之后主动做些什么来让这些流失效（例如无法枚举用户的流对象），
   本批没有设计该实验，故不对"Remold 能否缓解"下结论。
