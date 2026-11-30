# LA-X03 实测记录 · 同形 N 对 N 歧义：算法必须拒绝猜测而不是制造伪双射

> **文档类型**：实测记录（只登记读数与口径；实现状态以 [`docs/status.md`](../status.md) 为准）

本文件登记探针 `tests/adversarial/anon-ambiguity` 的口径与读数。怎么跑、控制项如何具备杀伤力见
[`../../tests/adversarial/anon-ambiguity/README.md`](../../tests/adversarial/anon-ambiguity/README.md)；
被审的机制边界见 [`../topology/04-tiers-and-rejection.md`](../topology/04-tiers-and-rejection.md)。

## 1. 命题与口径

**歧义必须被识别，不能被算法悄悄消除。** 算法不得因为"物理名相同 / ordinal 相同 / 遍历顺序相同 /
候选数量刚好相等"就造出一组未经证实的双射。

- **夹具**：`la.Host.make()` 里三个匿名类，同接口 `la/Task`、空字段表、同声明方法表、无 `invokedynamic`、
  无 `lambda$`、无子类，三者只差字符串字面量（`a1`/`a2`/`a3`）；Tier 3.5 的方法体相似度按规格排除字面量。
  真实 class 文件逐项计算出的证据面：`distinct_shapes=1 of 3`（除内容哈希外每一项都相同）、
  `distinct_hashes=3 of 3`（不是同一份字节，所以 Tier 1 也配不上）。
- **V2** 同样三者同形，并把前两个候选的字面量对调（`a1`→`b2`、`a2`→`b1`）——这一笔让"按序号猜"的后果
  **可观测**：ordinal 伪双射会把旧实例 1 绑到"本来是第二个"的实现上。
- **三层分开判**：分析层（判决）、提交层（改了哪些类）、实例层（旧实例跑哪个体）。每层只断言本层，
  互不代偿；终局判据是实例调用 `kind()` 返回什么，类名/映射计数/`AlignmentStats`/日志文本只作诊断。

## 2. 读数（`bash tests/adversarial/anon-ambiguity/run.sh --strict`，exit 0，`pass=7 fail=0 control_bad=0 crash=0 inconclusive=0`）

| 层 | 行 | 实测 |
|:--|:--|:--|
| 分析 | `analysis/main` | `strict.rejected=true`，理由点名 `6 candidate pair(s) lack unique evidence`；`ambiguousPairs=6`；`topoCandBefore=9 → topoCandAfter=9`（拓扑过滤没有消解歧义）；`T1=0`、`topology=0`；`orphans=3` |
| 分析（对照） | `analysis/unique` | `distinct_shapes=2 of 2`、`strict.rejected=false`、`T3=2`、`renameMap` 2 条 ⇒ 安全门不误拒唯一证据组 |
| 提交 | `commit/main` | `orphans=3/3`；未配对的新类被推到新编号 `Host$1→Host$4`、`Host$2→Host$5`、`Host$3→Host$6`；目标名不重复 |
| 提交（对照） | `commit/unique` | `matched=2/2` |
| 实例 | `live/main` | `redefinitions=0`、`kept=3/3`（整组被拒 ⇒ 旧实例继续跑旧版本，这是预期而不是缺陷） |
| 实例（对照，必须有牙） | `live/naive-ordinal` | 按预期**红**：`a1→b2`、`a2→b1`、`a3→b3`，`kept=0/3` |
| 实例（对照） | `live/unique` | `u1-a→u2-a`、`u1-b→u2-b`、`kept=2/2` |

`AlignmentStats[T1=0, T2=0, T3=0, T4=0, ambiguous=0, ambiguousPairs=6, topology=0, topoCandBefore=9,
topoCandAfter=9, new=3, orphans=3, bodySim=0, zeroScanPair=0]`（非严格模式同一夹具，诊断用）。

## 3. 已观测结论（只写读数）

1. 三个同形候选在全证据面上不可区分，严格模式**拒绝整个宿主组**并点名"缺唯一证据"，非严格模式把歧义
   **计数**（`ambiguousPairs=6`）而不是消解，三个旧类全部成为孤儿。
2. 提交阶段没有把旧名让给新类：孤儿保持原名不动，新类推到 `Host$4..6`，目标名不重复。
3. 整组被拒后**零次重定义**，旧实例继续执行旧版本逻辑（对这三个实例等于热更不生效，但不会执行别人的实现）。
4. 换成 ordinal 伪双射后旧实例立刻互相串位（`kept=0/3`）——"静默对调旧实例实现"是实测存在的风险形态，
   不是假想；因此这条对照必须红，红了才算载体有牙。
5. 唯一证据对照组（`analysis/unique` / `commit/unique` / `live/unique`）证明安全门不会为了"省事"整族拒绝
   明确可识别的候选——否则"全拒绝"也能让主场景变绿。

## 4. 变异（单点击杀）

产品实现不在本批次写域内（`battle_mutation` 拒改 `tests/`），等价单点击杀内置于载体：把 fail-closed 判决换成
"按 ordinal 造双射" → `live/naive-ordinal` 红在
`old instances kept their own identity under the ordinal mapping (0/3)`，其余六行保持绿，即**只红一条**。

## 5. 未覆盖（口径边界）

- 非严格模式的"孤儿化"只是保守退化，不等于安全：用户看到的"热更成功"对这些实例不生效，日志里有明文告警。
- 本载体的候选无字段、无基类变化，**不覆盖** `LayoutGate` 的布局判定；也**不覆盖** Kotlin `$1` 命名形态、
  局部变量改名、深度 >1 的级联树——那些分属其他 Tier。
- 与 `LA-X02`（100 类大规模重排）**不共享判据**：两者各有独立载体、独立 Oracle，任一方失败不会互相掩盖。
