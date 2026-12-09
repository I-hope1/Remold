# MX-INV3 · R3 · C6 顺序 Oracle

> **文档类型**：实测记录（只登记读数；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 本批目标：把 C6 的「按首次出现顺序」从「容器语义保证」变成**独立行为 Oracle**。
> 结论：**契约原文确实写了顺序**（所以它不是实现细节），但本树没有多目标 flush 载体，两个独立读数都没取到，
> 因此本批记 `INCONCLUSIVE`，**没有**用容器语义冒充行为证据。

`VERDICT INCONCLUSIVE`

## 0. R3A2 修正记录（本批新增，旧结论保留在下方作为历史）

**① 路径笔误（已纠正）**：上一批写「`mxin3-r2` 是空目录」是**我的笔误**——真实目录是 `tests/adversarial/mx-inv3-r2/`
（带连字符），它存在且有 `run.sh` / `README.md`。**`NOT_CONSTRUCTED` 只能用于「产品/平台机制不提供」，不能用于「我没找到」**，
所以那条表述本身是错的，本批先核对路径再判定。

**② 真实载体核对（逐个实测，不是照抄）**：

| 载体 | 是否存在 | 对 C6 是否可用 | 原因 |
|:--|:--|:--|:--|
| `tests/adversarial/mx-inv3-r2/run.sh` | **存在** | **不可用** | 它是源码 grep 型契约 row，没有运行期序列 |
| `tests/adversarial/pending-lifecycle/run.sh` | **存在**（每 row 一个子 JVM、真 agent、17 个 row） | **不可用** | 它驱动的是**核心 patch 台账**（`PENDING`/`PENDING_INNER` 之外的 pending 生命周期），**不是 `MixinHotSwap` 的捕获列表**；主体不对 |
| `tests/adversarial/mixin-capture/run.sh` | **存在** | **不可用** | 真实 Mixin 会话，但**单 host**，没有多目标同轮 flush |

载体读数（`check.sh`）：`carrier.present` 三条全为真、`carrier.multiTargetFlush=none`。

**③ 结论更新：不是路径问题，也不是机制不支持，而是「没有多目标 flush 载体」。**
产品侧机制是有的——`MixinHotSwap.flushPendingTargets` 逐目标迭代（`:360`/`:509` 提交到 `WORKER`），
所以 C6 的顺序**可观测**；缺的是**一次 flush 里 ≥3 个目标**的夹具（现有三个载体都做不到）。
按 BRIEF 的区分：这既不是「机制不支持」（→ 不用 `NOT_CONSTRUCTED`），也不是「找错路径」（→ 路径已核实），
因此结论仍是 `INCONCLUSIVE`，但理由换成了准确的那一条。

**④ 本 Oracle 在什么输入下会判红（BRIEF 要求的必答行）**：

> **声明顺序 `B, A`；触发顺序 `A` 先、`B` 后。**
> 此时捕获列表（被测对象）读作 `B, A`，运行轨迹读作 `A, B`，断言 `trace == declared` 为 **false** ⇒ 该 row 必须 **exit 1**。
> 若在这个输入上仍然是绿的，说明它把轨迹或捕获列表自己跟自己比了一遍，**对 C6 没有任何约束力**。

**⑤ 退出码**：`--only c6` 经 R3B 的派发器得到 **exit 5 + `ROW c6: INCONCLUSIVE`**（派发器把 5 定义为 INCONCLUSIVE、4 定义为
NOT_CONSTRUCTED）。这里**故意用 5 而不是 4**：机制在、载体缺，属 INCONCLUSIVE；用 4 会把「我没建载体」错记成「机制不支持」。

## 0b. R3A3 止损读数：捕获列表顺序与执行顺序**不会**分歧（源码依据）

`MixinHotSwap.flushPendingTargets` 的实现顺序（逐字读，不是推断）：

```
synchronized (PENDING_LOCK) {
    batch = new ArrayList<>(PENDING);          // ← 快照，保留 LinkedHashSet 的首次出现顺序
    PENDING.clear();
    …
}
…
for (Class<?> candidate : inst.getAllLoadedClasses()) { … loaded.putIfAbsent(…) }   // ← 只建查找表，不决定顺序
…
for (String name : batch) {                    // ← 真正的执行循环：迭代的就是那份快照
```

**判定**：执行顺序**就是**捕获列表顺序——`for (String name : batch)` 迭代的是 `new ArrayList<>(PENDING)` 的副本，
中间那段 `getAllLoadedClasses()` 只往 `HashMap loaded` 里填查找表，**不参与执行次序**。

⇒ **「捕获列表顺序」与「执行顺序」在本实现里不可能分歧。**
⇒ 因此「把执行顺序当作捕获列表的独立 Oracle」在结构上是**自比较**（一个 list 与它自己的副本比），不构成独立性。
⇒ C6 真正可检验的命题是：**首次出现顺序（捕获）是否等于夹具声明的触发顺序**，其中
  - expected = 夹具**写死的触发顺序常量**（不是配置里的声明次序，也不是从 `PENDING` 读回来的）；
  - observed = 逐目标 redefine 的实际调用次序（因为执行循环就是迭代快照，它**是**捕获顺序的忠实投影）；
  - 捕获列表本身是被测对象：若 `PENDING` 换成无序容器，observed 会偏离 expected ⇒ 该断言能判红。

**这条读数改变了什么**：它否掉了「两个顺序可能分歧」这个假设（本来可能是 Oracle 不存在的原因），
但没有否掉 Oracle 本身——只要 expected 取自**夹具写死的触发顺序**，断言就有约束力。
缺的仍然是那个夹具（≥3 host、一次 flush）。

**判红输入（本批未执行，如实记）**：夹具触发 `A` 先、`B` 后，而期望常量写成 `B, A` ⇒ observed `A, B` ≠ expected `B, A` ⇒ **必须 exit 1**。
在真实夹具里这条等价于「把 `PENDING` 换成 `HashSet` 后 observed 偏离 expected」。

## 0c. C6 批次（`task-92`）如何推进

本批（`42-mxin3-c6-flush-order.md`）的目标是把 §0b 的结论做成夹具。**已核实的三项要件**：产品入队入口
`handleIfMixin` 存在；`flushPendingTargets` 迭代 `new ArrayList<>(PENDING)` 快照（两顺序同源）；`ClassFileTransformer`
可在 `classBeingLoadHook` 回调里按 `classBeingRedefined` 记录 redefine 顺序（标准 JVMTI 通道，不读私有集合）。
**仍缺**：三 host 一次 flush 的驱动（mixin 配置 ×3、mixin 字节 ×3、`handleIfMixin` 序列、flush 完成同步）。
因此本节**不覆盖**下方 INCONCLUSIVE 结论——它仍然有效；新增记录见 42 号文档 §1、§5。

## 1. 契约性质判定（引 23 号原文）

`docs/adversarial/23-mx-inv3-state-contract.md` 第 46 行，C6 原文逐字：

```
| C6 | 列表内容 = 该轮受影响目标点分名，**去重**、按首次出现顺序 | `LinkedHashSet(:74)` + `:332-335` 并集 | 顺序漂移 ⇒ "第 N 个目标"类断言假红/假绿 |
```

判定：**「按首次出现顺序」写在契约的「内容」列里**，与「去重」并列，且第三列把顺序漂移列为风险 ⇒ 这是
**产品保证**，不是容器类型的偶然副产品。因此本批**不能**走 `NOT_A_GUARANTEE`（那条只在原文没写顺序时成立）。

载体读数（`tests/adversarial/mxin3-r3/c6/run.sh`）：`contract.statesOrder=true`；结构事实与 30 号矩阵一致
（`PENDING = new LinkedHashSet<>` @`:74`、`PENDING_INNER = new LinkedHashMap<>` @`:84`，两项均命中）。

## 2. expected 的独立来源（设计，未取到读数）

`expected` 必须来自**与被测集合无关的第三方事实**：夹具里**写死的声明顺序**（例如常量 `DECLARED = {B, C, A}`），
**不得**从 `PENDING`/`PENDING_INNER` 读回来再比——那是同源自证。三种候选的独立性递减：

| 来源 | 独立性 | 用途 |
|:--|:--|:--|
| 声明顺序（源码/配置里目标被提及的先后） | 最独立 | **expected** |
| 运行时 `redefineClasses` 实际调用次序 | 高（业务行为踪迹，不是内部集合） | **observed** |
| 同轮两次独立捕获互证 | 不独立（同一个 bug 会同时污染两次） | 不采用 |

## 3. observed 的轨迹采集方式（设计，未取到读数）

按 BRIEF 的口径，C6 的**产品投影**是 `flushPendingTargets` 逐目标 `redefineClasses` 的**调用顺序**（它按列表迭代）。
因此需要**三种顺序分别列出**，避免把注入顺序当成捕获顺序：

| 列 | 含义 | C6 断言的是哪一个 |
|:--|:--|:--|
| 声明顺序 | 夹具声明目标的先后 | 作为 expected |
| **redefine 调用顺序** | 同一轮内各目标被 redefine 的先后 | **observed（C6 直接投影）** |
| handler 执行顺序 | 各 host 的 patch handler 实际执行先后 | **只作第三列对照**；受注入点位置影响，**不能**替代 observed |

## 4. 四个场景读数

**全部未取到**（无载体）。设计如下，供后续批次直接实现：

| 场景 | 输入 | 预期 observed |
|:--|:--|:--|
| 正确顺序 | 声明 `{A, B, C}` | redefine 顺序 = `A, B, C` |
| 逆序 | 容器换成 `HashSet`，或插入顺序反转 | observed ≠ `A, B, C`（且随容器变化） |
| 重复 | 同目标出现两次 | 去重后**只 redefine 一次** |
| 遗漏 | 少一个目标 | 序列缺项，且缺的正是被去掉的那个 |

## 5. 反向对照（设计，未取到读数）

把声明顺序 `{A, B, C}` 换成 `{C, B, A}`，断言 **observed 随输入改变**；若 observed 不随输入变化，说明测到的
是固定集合而不是顺序。BRIEF 补充的更严格形态：构造「**声明顺序与捕获顺序可以不同**」的输入（先声明 B 后声明 A，
但让 A 先被触发），若 Oracle 仍报一致 ⇒ 它其实在测别的东西（注入顺序），不是 C6。

## 6. 变异（两栏，未执行）

`require_mutation: true`，计划两条独立 trial（**本批未执行**，因为 Oracle 不存在时变异无意义——击杀一个不存在的
断言不构成证据）：

| trial | 变异 | 预期失败行（不同断言、不同原因） | 本批结果 |
|:--|:--|:--|:--|
| 1 交换顺序 | 入队处逆序插入 / `flushPendingTargets` 里 `List` 反转 | 顺序断言：`observed=[C,B,A] expected=[A,B,C]`（**顺序错**） | 未执行（无 Oracle） |
| 2 破坏去重 | `LinkedHashSet` → 允许重复的容器 | 去重断言：`redefineCount(A)=2`（**重复执行**，与 trial 1 不同原因） | 未执行（无 Oracle） |

## 7. VERDICT

```
VERDICT INCONCLUSIVE
```

（**本行覆盖 R3A 的同名结论，但结论值没变**：R3A 的理由是"没载体"，其中掺了路径笔误；R3A2 已把理由修正为
"机制在、多目标载体缺"，并给出可判红的具体输入。旧结论与旧理由保留在 §0 作为历史。）

契约写了顺序（§1），但**两个独立读数都不存在**：本树没有多目标 flush 载体（现有 `tests/adversarial/` 下
`mxin3-r2` 为空目录，`mixin-capture` 属另一批次 R3B 的写域），因此不能把「容器是 `LinkedHashSet`」当成顺序证据。

## 8. 未覆盖

- `expected`（声明顺序常量）与 `observed`（redefine 调用次序）两个读数、四个场景、反向对照、两条变异：**全部未执行**。
- 载体 `tests/adversarial/mxin3-r3/c6/check.sh`（派发器要求 `check.sh`）当前只做三件事：核对契约原文措辞、核对矩阵引用的结构事实；任一
  不成立即 **exit 1**（fail-closed），都成立但仍无行为读数 ⇒ **exit 5 + `INCONCLUSIVE:`**；另有载体核对与判红输入说明。
- 未触碰 `30-mxin3-r2-contracts.md` 与 `tests/adversarial/mixin-capture/**`（R3B 写域）；未改产品代码。
- Fabric/NeoForge、JBR 17、Windows 路径：未执行。
