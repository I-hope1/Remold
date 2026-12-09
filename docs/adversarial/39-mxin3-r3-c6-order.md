# MX-INV3 · R3 · C6 顺序 Oracle

> **文档类型**：实测记录（只登记读数；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 本批目标：把 C6 的「按首次出现顺序」从「容器语义保证」变成**独立行为 Oracle**。
> 结论：**契约原文确实写了顺序**（所以它不是实现细节），但本树没有多目标 flush 载体，两个独立读数都没取到，
> 因此本批记 `INCONCLUSIVE`，**没有**用容器语义冒充行为证据。

`VERDICT INCONCLUSIVE`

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

契约写了顺序（§1），但**两个独立读数都不存在**：本树没有多目标 flush 载体（现有 `tests/adversarial/` 下
`mxin3-r2` 为空目录，`mixin-capture` 属另一批次 R3B 的写域），因此不能把「容器是 `LinkedHashSet`」当成顺序证据。

## 8. 未覆盖

- `expected`（声明顺序常量）与 `observed`（redefine 调用次序）两个读数、四个场景、反向对照、两条变异：**全部未执行**。
- 载体 `tests/adversarial/mxin3-r3/c6/run.sh` 当前只做两件事：核对契约原文措辞、核对矩阵引用的结构事实；两者任一
  不成立即 **exit 1**（fail-closed），两者都成立但仍无行为读数 ⇒ **exit 4 + `INCONCLUSIVE:`**。
- 未触碰 `30-mxin3-r2-contracts.md` 与 `tests/adversarial/mixin-capture/**`（R3B 写域）；未改产品代码。
- Fabric/NeoForge、JBR 17、Windows 路径：未执行。
