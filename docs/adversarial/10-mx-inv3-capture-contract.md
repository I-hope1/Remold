# MX-INV-3 契约（第一批）· 捕获列表的所有者、拒绝入口与恢复能力

> **文档类型**：决策记录（契约与调用链；不登记实现状态——机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 本批**未修改任何生产代码**（`plugin-mixin/src`、`core/src` 一行未动）。所有行号取自
> `feat/mx-inv3-capture@d1b8b2d`。

## 1. 捕获列表的所有者与生命周期

**结论：捕获列表属于 JVM 层（`plugin-mixin` 类加载器级静态状态），既不属于 Mixin 会话，也不属于线程或单次请求。**

证据（字段位置 + 修饰符）：

| 状态 | 声明 | 位置 | 层 |
|:--|:--|:--|:--|
| `PENDING`（目标类点分名，按发现顺序去重） | `private static final Set<String> = new LinkedHashSet<>()` | `MixinHotSwap.java:74`，锁 `PENDING_LOCK:71` | JVM（类加载器级） |
| `PENDING_INNER`（Mixin → 模板内部类内部名） | `private static final Map<String, Set<String>> = new LinkedHashMap<>()` | `MixinHotSwap.java:84`，同一把锁 | JVM |
| `SNAPSHOTS`（上一次成功 reload 的成员快照） | `ConcurrentHashMap` | `MixinHotSwap.java:69` | JVM |
| `LAST_RELOADED_BYTES`（跳过同字节重复 reload） | `ConcurrentHashMap` | `MixinHotSwap.java:87` | JVM |
| `BLOCKED`（宿主目标类被原子中止） | `Set<String>`（键 = **宿主目标类**） | `MixinInnerClassHotSwap.java:83` | JVM |
| `SyntheticAbortLedger`（合成类 + **候选签名** 已被拒） | 会话内账本 | `MixinInnerClassHotSwap.java:567/574/592/599` | JVM（进程生命周期） |

生命周期（创建 → 追加 → 消费 → 清理）：

1. **追加（捕获）**：`handleIfMixin`（`MixinHotSwap.java:130`）→ reload/登记成功后
   `synchronized (PENDING_LOCK) { PENDING.addAll(targets); }`（`:357-358`）→ `WORKER.execute(flushPendingTargets)`（`:360`）。
   内部类走 `PENDING_INNER`（`:506-507`）+ 同一 worker；外部入口 `scheduleTargets`（`:532-539`）同形。
   `targets` 在 retarget 时是 `旧目标 ∪ retarget.affected()` 的 `LinkedHashSet` 并集（`:332-335`），**顺序 = 首次出现顺序**。
2. **消费**：`flushPendingTargets`（`:707`）在锁内 `new ArrayList<>(PENDING)` 之后 **`PENDING.clear()`**（`:714-715`）、
   `PENDING_INNER` 同样取走并 `clear()`（`:717-720`）——即 **取走并清空（take-and-clear）**，没有"失败后放回"的路径。
3. **执行**：单线程 `WORKER`（`:97`，线程名 `remold-mixin-hotswap`）串行跑；因此同一会话内不会有两个 flush 并发
   消耗同一份列表，但**调用方不能假设 flush 在自己的调用栈内完成**（异步）。
4. **清理**：`BLOCKED` 在**该目标下一次进入 flush 时**被 `clearBlocked`（`MixinHotSwap.java:772` 附近：
   `if (MixinInnerClassHotSwap.isBlocked(name)) clearBlocked(name);`）；`SyntheticAbortLedger` 不清理，
   所以**同一份候选字节在一个会话里只被拒一次评估**，改捕获列表才会产生新候选。

## 2. 拒绝的真实入口（枚举 + 本批选哪一个）

| # | 入口 | 触发条件 | 后果 | 会话内可恢复？ |
|:--|:--|:--|:--|:--|
| R1 | `MixinReWeaver.reweave` 抛 `Abort`（`:55`、`:100`） | 宿主在本轮已被标 `BLOCKED`（织入前/织入后 refeed 判定合成类不安全） | 本次 `redefineClasses` **一次都不发生** | 是（换候选） |
| R2 | `MixinInnerClassHotSwap.redefineSyntheticSafely` 返回 false | 闸 1 字段表变化 / 闸 2 `<init>` 描述符非超集 / 闸 3 已加载字段非子集 / 闸 4 无基线字节 | 合成类不落地 → 宿主被 `blockHost` 标 `BLOCKED`（`:741`） | 闸 1~3 换候选可恢复；**闸 4 明确要求重启** |
| R3 | `RemoldAgent.redefineDynamic` 返回 false（LayoutGate 拒绝） | 结构化热更被安全门拒（字段增删违反布局规则） | 宿主保持旧字节 | 是（改回一致捕获列表） |
| R4 | JVM 级失败（`InternalError`/`VerifyError`） | VM 元数据已不一致 | 宿主可能半状态 | **否**（产品明确要求重启） |
| R5 | VM poisoned（`isVmRedefinitionPoisoned`） | 之前发生过 JVM 级失败 | 后续重定义被抑制 | 否 |

**本批选 R2（合成类字段表变化 → 宿主原子中止）作为"拒绝"**，理由：

- 它是**真正的原子中止**：`redefineClasses` 一次都没发生，host 与 synthetic 一起停在旧版
  （`MixinHotSwap.java:790-796` 的 warn 明写 "nothing was half-applied"），因此"拒绝后宿主仍跑旧行为"是可断言的干净基线；
- 它有**产品自带的恢复指令**："change the capture list … to start a new candidate"（`MixinInnerClassHotSwap.java:592-594`），
  正好就是战役要验证的「拒绝 → 后续合法请求 → 恢复」；
- 它**不污染 VM**，满足 K1（不重启 JVM）；R4/R5 天然不可恢复，拿它们测"恢复能力"只会证明"必须重启"。

## 2.1 改判：第二批从 R2 换到 R3（历史保留，改判原因如下）

第二批按 §2 选定的 R2 搭载体时，实测到 R2 在离线环境**不可达**，因此改选 R3。原 §2 的选型理由保留在上面，
不删除历史。

**R2 为什么不可达（实测）**：合成类闸比较的是"已加载的合成内部类 vs 本轮新生成的字节"，而**合成内部类的
`defineClass` 是平台的活**——裸 JVM 里没有任何东西做它：

```
[Mixin] synthetic inner class mxat.app.Target$Anonymous$<hash> field table vs loaded: loaded=[] fresh=[val$cir; this$0;]
[Mixin] pre-generated 1 synthetic inner class(es) for mxat.app.Target before the InitFix metadata scan
→ 首次调用：NoClassDefFoundError: mxat/app/Target$Anonymous$<hash>
```

名字是稳定的、字节也已登记，但闸永远看到 `loaded=[]`、永不拒绝，连基线候选都跑不起来。
**这是测试基础设施边界，不是产品缺陷**：R2 的覆盖需要平台等价 define（Fabric/Forge 真机），列为缺口；
载体不得自己写一段"替平台 define"的钩子——那会让"产品行为"与"载体替身"再也分不开。

**R3 首轮实测：字段级结构变化被产品**容忍**，不构成拒绝**。两次候选都被接受（`redefineDynamic=true`）：

| 候选 | 期望 | 实测 |
|:--|:--|:--|
| 删除具名字段 `count` | `REMOVED_FIELD` 拒绝 | 接受；`[MIXIN-ALIGN] retained 1 tombstone field(s) for baseline field(s) removed by the re-weave ([countI])`，`[LAYOUT-READERS] dangling=0` |
| 同名字段改类型 `int`→`long` | `CHANGED_FIELD_TYPE` 拒绝 | 接受；同上（`[countJ]`） |

即：`alignMixinGeneratedMembers` 把被删/被改的基线字段留成**墓碑字段**，实例布局保持不变，于是布局门无需拒绝。
这条对"拒绝入口选谁"很关键——**字段形态不是 R3 的可触发面**。下一步要试的是"删除仍被批次外读者引用的
**方法**"（`LAYOUT-READERS` 的 `dangling` 计数正是这个判据）或枚举常量顺序，二者都还没实测。

**R3 第二轮实测：删方法 + 真批次外读者，门也没拒**。两轮尝试都实测了：

| 轮 | 候选 | 期望 | 实测 |
|:--|:--|:--|:--|
| 1 | 删除 `tag()`，探针**反射**调用 | 拒 | 接受；`dangling=0`（反射不产生 `Methodref`，扫描看不到读者） |
| 2 | 删除 `tag()`，探针**直接调用**（编译期 `invokevirtual`） | 拒 | 仍接受；`[LAYOUT-READERS] scanned 1 class(es) … dangling=0`，而宿主重定义后探针**当场抛 `NoSuchMethodError`** |

即：读者扫描的**作用域没有覆盖载体的类**（只扫了 1 个类），于是"批次外读者确实存在且真的会在运行期炸"这条
事实，没有进入 `dangling` 判据。这不是载体构造失败，是**可观测的产品行为**——按本批纪律只记录、不改生产代码。

**结论（第二批）**：本环境里 Mixin 拒绝**无法构造**——
- R2：合成内部类的 `defineClass` 是平台的活，裸 JVM 无物可做（`loaded=[]` → 永不拒绝 → `NoClassDefFoundError`）；
- R3 字段形态：被 `alignMixinGeneratedMembers` 的墓碑字段吸收（布局不变，门无需拒绝）；
- R3 方法形态 + 真批次外读者：读者扫描作用域不含载体类，`dangling=0`，门放行，随后运行期 `NoSuchMethodError`。

因此第二批的三组对照只能到"合法基线 + 恢复轮"（两者都实测绿），"仅拒绝/拒绝后恢复"两行保持
`INCONCLUSIVE`，`--strict` 保持非零。要覆盖 R2/R3，需要**平台等价环境**（Fabric/Forge 真机负责 define 合成类、
且读者扫描能看见真实宿主读者），或先修读者扫描的作用域——后者属于产品侧问题，需另开最小修复 PR。


> **依赖标注（第三批盘点加）**：§2.1 与 §2.2 的表格把 `[LAYOUT-READERS] … dangling=0` 当作"门放行"的证据。
> 该读数**依赖 `dangling=0`，受 [`docs/status.md`](../status.md) 风险 42 影响**——根集为空时
> `scanned()` 仍返回 `true`，"扫过且确实没有读者"与"根本没扫到读者"无法区分。结论本身（墓碑吸收字段变化、
> 方法路径放行后运行期 `NoSuchMethodError`）不因此翻转，但**不得**被引用为"读者确实不存在"的证据。
> 影响面清单见 [`14-dangling0-inventory.md`](14-dangling0-inventory.md)。

## 2.2 止损结论（第二批收口）

两轮上限用完，**本环境无法构造 Mixin 拒绝**——这是本批的有效结论，不再拓宽触发面。三条路径读数：

| 路径 | 候选 | 期望 | 实测读数 |
|:--|:--|:--|:--|
| R2 合成类闸 | 混入匿名内部类的 mixin | 闸拒绝 | `field table vs loaded: loaded=[] fresh=[val$cir; this$0;]` → `pre-generated 1 synthetic inner class(es)` → `NoClassDefFoundError: mxat/app/Target$Anonymous$<hash>` |
| R3 字段 | 删字段 / 改字段类型 | `REMOVED_FIELD` / `CHANGED_FIELD_TYPE` | 接受；`[MIXIN-ALIGN] retained 1 tombstone field(s) … ([countI]/[countJ])`、`dangling=0` |
| R3 方法 | 删除载体真调的 `tag()`（直接 `invokevirtual`） | 拒绝 | 接受；`[LAYOUT-READERS] scanned 1 class(es) … dangling=0`，随后载体抛 `NoSuchMethodError` |

登记为风险 41（覆盖面边界）与风险 42（`LAYOUT-READERS` 扫描范围，已观测未定位）。第二批的可交付部分是
**合法基线 + 捕获列表生命周期**（同会话、`bootCount=1`），拒绝两行保持 `INCONCLUSIVE`。

## 3. 拒绝前后的状态转移表

以 R2 的一轮为例（目标 `T`，合成类 `S`，捕获列表 X → 被拒；随后改为 Y）：

| 状态 | 拒绝前 | 拒绝这一轮 | 下一轮（改 Y 后） |
|:--|:--|:--|:--|
| `PENDING` / `PENDING_INNER` | 含 `T` | **flush 开头已取走并清空**，拒绝后**不放回**（`:714-720`） | 必须由**新的捕获事件**重新加入；不能指望旧批次重试 |
| `BLOCKED(T)` | 无 | **置位**（`:741`），本轮结束**不清** | 在该目标进入 flush 时被 `clearBlocked`（`:774`），但见下一行 |
| `SyntheticAbortLedger[(S, sig_X)]` | 无 | **记录**（`:599`） | 仍在；`sig_X` 再次出现会被直接拒（`:591-594`），**不重新评估** |
| `LAST_RELOADED_BYTES[mixin]` | v1 | 拒绝前已在 reload 成功路径写入（`:352`） | 若 bytes 不变则 `alreadyReloaded` 跳过 reload（`:89-92`） |
| `SNAPSHOTS[mixin]` | 旧快照 | 随成功 reload 推进 | 不变 |
| 宿主 `T` 的类字节 | 已加载旧版 | **不变**（原子中止） | 换代到 Y 的织入产物 |
| 合成类 `S` 的类字节 | 旧版 | **不变** | 换代 |
| `GATE_REJECTED` / `FIELD_CHANGED` 计数 | — | 同一候选只计一次（`:567-578`） | 新候选再计一次 |

**要点（供第二批断言）**：拒绝**不会**回滚捕获列表，也**不会**清空 `BLOCKED`（清空发生在本轮之外），
更**不会**让同一候选在会话内被重新评估。因此「恢复」必须由**一次新的、候选字节不同的合法请求**驱动。

## 4. 调用链（带 `文件:行`）

拒绝轮：

```
MixinBytecodeBridge.java:23            MixinHotSwap.handleIfMixin(dotName, sourceBytes)
MixinHotSwap.java:130                 → handleIfMixin0
MixinHotSwap.java:352/357-358         LAST_RELOADED_BYTES.put(...) → PENDING.addAll(targets)
MixinHotSwap.java:360                 → WORKER.execute(flushPendingTargets)
MixinHotSwap.java:707-720             flushPendingTargets：锁内 take-and-clear
MixinHotSwap.java:773-775             isBlocked(name) → clearBlocked(name)（清上一轮的标记）
MixinHotSwap.java:777                 RemoldAgent.redefineDynamic(target, originalBytes)
  └─ MixinReWeaver.reweave(...)       :55 具 BLOCKED → 抛 Abort；:100 refeed 后再判
     └─ MixinInnerClassHotSwap.redefineSyntheticSafely(...)  :552-600 闸 1 字段表变化
        └─ blockHost(T)               :741 置 BLOCKED
MixinHotSwap.java:790-796             ok == false 且 isBlocked → 原子中止告警（"nothing was half-applied"）
```

恢复轮（同一会话，候选 Y）：

```
再次触发捕获 → MixinHotSwap.java:357-360 → flush（:707）
  :773-775  clearBlocked(T)（仅清标记，不清账本）
  :777      redefineDynamic → reweave：:55 已不再 BLOCKED
  SyntheticAbortLedger 查询用 sig_Y ≠ sig_X → 不命中抑制（:591）
  :599  记录 sig_Y；闸 1~3 通过 → 合成类 redefineSyntheticSafely 执行
  → 宿主 redefine 成功 → :781-786 成功日志
```

## 5. 可检查契约

每条都写成可断言句，并标注推导来源与违反时的可见现象。**不预设"拒绝即删除"或"拒绝即清空"**。

| id | 契约 | 从哪段产品语义推出 | 违反时可见什么 |
|:--|:--|:--|:--|
| **C1** | 被拒轮结束后，`PENDING`/`PENDING_INNER` 为空（take-and-clear），被拒目标**不在**队列里等待自动重试 | `:714-720` 取走即清空，无回填路径 | 若实现"回填"，同一候选会被立刻重试 → 与 `SyntheticAbortLedger` 的抑制语义冲突，日志出现重复 `stays aborted` |
| **C2** | 被拒轮结束后 `BLOCKED(T)` == true，且**同一会话内不会自行清除**（清除只发生在下一轮 flush 的目标循环里） | `:741` 置位；`:774` 是下一轮入口 | 若被拒后 `isBlocked` 立刻为 false，说明有人提前清了标记 → `reweave:55` 不再中止，宿主可能被洗成无钩子版本 |
| **C3** | 同一候选字节（同签名）在会话内**不会**被重新评估，重试必须被"stays aborted"抑制且计数不变 | `:567-578`、`:591-594` | 若同签名重试使 `GATE_REJECTED` 增长，说明抑制失效（真机曾每轮 +3） |
| **C4** | 换成**不同候选**（捕获列表改变导致字节变）后，同一会话内该目标必须成功 redefine，**无需重启** | `:592-594` 的恢复指令 + `:772-774` 的清标记 | 若失败且无 `Abort`，说明候选签名未变（测试其实没改捕获列表） |
| **C5** | 被拒轮**零部分应用**：宿主与合成类字节都保持上一版；恢复轮的宿主行为必须切换到新捕获列表的行为 | `:786-796` "nothing was half-applied" + `reweave` 注释的 washout 论证 | 若被拒轮宿主已带新钩子，说明 `Abort` 没有被正确抛出 |
| **C6** | 列表内容 = 该轮所有受影响目标点分名，**去重**、**按首次出现顺序**；retarget 时为旧目标 ∪ 新目标的并集顺序 | `LinkedHashSet`（`:74`）+ `:332-335` 的并集构造 | 顺序漂移会让"第 N 个目标"类断言假红/假绿 |
| **C7** | 捕获发生在 **reload/登记成功之后**；reload 失败或被拒的模板**不进**列表，也不推进快照 | `:347-357`（成功路径才 `addAll`） | 若被拒模板进了列表，下一次重试会拿错误基线算增量 |
| **C8** | 闸 4（无基线字节）拒绝后**要求重启**，不得静默降级为"原样返回入参" | `redefineSyntheticSafely` 注释规则 4 + `reweave` 的 washout 论证 | 若静默返回原字节，宿主会被重定义成无钩子版本（washout），且无任何告警 |

## 6. 第二批的测试设计

**三组对照（必须能区分"拒绝路径正确"与"恢复能力正确"）**：

| 组 | 序列 | 判据 |
|:--|:--|:--|
| 合法基线 | 捕获 Y → 生效 | 宿主行为 = Y 的行为；证明"没有拒绝时路径本身是通的" |
| 仅拒绝 | 捕获 X → 被拒 → 观察 | 宿主行为 = 旧行为（零部分应用）；`BLOCKED(T)`=true；同候选重试被抑制（C3） |
| 拒绝后合法 | 捕获 X → 被拒 → 捕获 Y → 生效 | 宿主行为切换到 Y；无需重启；C4 成立 |

**第二 Oracle（捕获列表之外的独立证据）**：

- **选运行时行为**（目标方法在 A/B 两种捕获列表下的可观测产物：返回值/副作用顺序），**不用**捕获列表自身的内容当真值，
  也**不用**重织入器的计数器或日志。理由：
  1. 捕获列表是**被测对象**，拿它做 Oracle 等于自证；
  2. JVM 不提供"读取当前已加载字节"的公开手段（`redefineClasses` 后没有回读 API），字节码侧只能观察**重织入产物**
     （`reweave` 的返回值）——那是被测路径内部的中间物，作为第二证据弱于行为；
  3. 行为若不可归因就会被计数污染，因此行为断言必须设计成**只有目标类自己能产生**（目标类自己写 trace，
     处理器只追加一个位置标记），与 `mixin-at` 的做法同源。
- **辅助证据（可选）**：`SyntheticAbortLedger` 的抑制命中与否（C3）用"同候选重试不改变计数"来观察，它是账本语义
  而非产品行为，因此**只作辅助，不作主判据**。

**环境前提（复用已验证结论，不重新证明）**：Mixin 启动前提由 `tests/adversarial/mixin-at` 的自建
`MixinService` shim 解决（`mxat.TestMixinService` + `IGlobalPropertyService` + 三个静默陷阱的规避方式见该载体
README 与 `docs/adversarial/09-mx-x02-at-injection.md`）。第二批应复用它，**不重建 Mixin 会话**（K1），也不许用
fake transformer 把测试做绿。

**第二批要防的空转**：
1. 只断言捕获列表内容 → 无法区分"列表对了但没生效"与"真恢复"（故需行为 Oracle）；
2. 用"再保存一次同样的内容"当恢复请求 → 候选签名不变，被 C3 抑制，测试会稳定地"看起来没恢复"；
3. 用睡眠代替有界等待 → flush 在 `WORKER` 上异步，必须等**可观测终局**（行为变化）而不是固定时延。

## 7. 本批发现的一处实现问题（未修，仅记录）

`MixinHotSwap.java:798-799` 出现**两个完全相同的 `else if` 条件**，第一个分支为空：

```java
} else if (RemoldAgent.lastRedefineFailedAtVmLevel() || RemoldAgent.isVmRedefinitionPoisoned(name)) {
} else if (RemoldAgent.lastRedefineFailedAtVmLevel() || RemoldAgent.isVmRedefinitionPoisoned(name)) {
    // 归因纠偏：JVM 级失败…RESTART the client. This is NOT a LayoutGate rejection.
```

后果：**第二个分支不可达**，于是 R4/R5（JVM 级失败 / VM poisoned）永远落到后面的
`isEnhancedHotswapEnabled()` 分支，用户被引导去"改字段 / 看 LayoutGate"——正是注释里要避免的误归因。
看起来是一次合并残留。**本批不改生产代码**；最小修复是把两行合成一条（删掉空的第一条）。对第二批的影响：
R4/R5 这两类拒绝**无法通过其预期告警观测**，所以第二批选定 R2 作为拒绝入口（§2）与此一致。
