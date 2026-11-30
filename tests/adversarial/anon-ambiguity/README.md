# LA-X03：N 对 N 同形歧义（批次 LA3 · 战役 battle-20261130160944-6a7d）

> 入口：`bash tests/adversarial/anon-ambiguity/run.sh --strict`
> 本载体只加测试与观测：不改匿名类匹配算法、不放宽 `LayoutGate`、无静默原名直通。

## 1. 命题

**歧义必须被识别，不能被算法悄悄消除。** 算法不得因为"物理名相同 / ordinal 相同 / 遍历顺序相同 /
候选数量刚好相等"就造出一组未经证实的双射。本载体用三个**真实编译器生成**的匿名类候选验证：
分析阶段是否拒绝猜测、提交阶段是否什么都不提交、存活实例是否继续跑自己的版本。

## 2. 凭什么认为"确实不可区分"（可复核证据）

夹具 `la.Host` 的三个匿名类都创建在**同一个方法** `make()[Lla/Task;` 里，实现**同一个接口** `la.Task`，
字段表为空，声明方法表相同，无 `invokedynamic`、无 `lambda$`、无子类。探针从**真实 class 文件**逐项
计算算法吃到的证据面（`results/analysis-main.log` 的 `OBS evidence.*`）：

```
super=java/lang/Object
ifaces=[la/Task]
fields=[]
methods=[<init>(Lla/Host;)V:0, kind()Ljava/lang/String;:1]
indy=0 lambdas=0
enclosing=la/Host#make()[Lla/Task;
contentHash=0993a4bb / 0eb36837 / 2b2c6826      <- 三者唯一不同的字段
```

- `evidence.distinct_shapes = 1 of 3`：除内容哈希外，三个候选的**每一项**证据完全相同。
- `evidence.distinct_hashes = 3 of 3`：三者不是同一份字节，所以 Tier 1（self hash 相同）**也配不上**；
  而内容哈希只有在字节完全相同时才相等，无法用来在三个不同候选之间选一个。
- 三个候选只差**字符串字面量**（`a1`/`a2`/`a3`）；Tier 3.5 的方法体相似度按规格**排除字面量**，
  严格模式下 Tier 3.5/Tier 4.5 根本不参与。
- 因此：**没有任何一项被算法消费的证据能区分它们**。这是构造出来的真歧义，不是"本来能区分却声称歧义"。

V2 侧同样三者同形，且把前两个候选的字面量对调（`a1`→`b2`、`a2`→`b1`）。这一笔让"按序号猜"的后果
**可观测**：ordinal 伪双射会把旧实例 1 绑到"本来是第二个"的实现上。

## 3. 三层分开验（不许混）

| 层 | 行 | 断言（只断言本层） | 实测 |
|:--|:--|:--|:--|
| 分析 | `analysis/main` | 三者证据形状全同；严格模式**拒绝整个宿主组**且理由点名"缺唯一证据"；非严格模式 `ambiguousPairs>0`（歧义被**计数**而不是被消解）；`T1=0 且 topology=0`（没有靠内容哈希/拓扑造配对） | 全绿：`strict.rejected=true`、`6 candidate pair(s) lack unique evidence`、`ambiguousPairs=6`、`topoCandBefore=9 → topoCandAfter=9`、`topology=0`、`orphans=3` |
| 分析（对照） | `analysis/unique` | 对照组两个匿名类的**结构证据不同**（一个多声明 `extra()`）→ 严格模式**不得误拒绝** | 全绿：`distinct_shapes=2 of 2`、`strict.rejected=false`、`T3=2`、`renameMap` 2 条 |
| 提交 | `commit/main` | 每个旧候选都成为孤儿（不会被重定义）；未配对的新类被推到**新编号**（`Host$1→Host$4…`），不抢占旧名；目标名不重复 | 全绿：`orphans=3/3`、`Host$1→Host$4, Host$2→Host$5, Host$3→Host$6`、`alignedTargets=[Host$4,Host$5,Host$6]` |
| 提交（对照） | `commit/unique` | 对照组每个候选都被提交到自己的对应物 | 全绿：`matched=2/2` |
| 实例 | `live/main` | 整组被拒 → **零次重定义**；旧实例继续执行**旧版本**行为（这是预期，不是缺陷） | 全绿：`redefinitions=0`、`kept=3/3`（`a1/a2/a3` 身份不变） |
| 实例（对照，必须有牙） | `live/naive-ordinal` | 换成 ordinal 伪双射 → **旧实例被绑到别的实现**，本行必须红 | 按预期红：`a1→b2`、`a2→b1`、`a3→b3`，`kept=0/3` |
| 实例（对照） | `live/unique` | 唯一证据组按已证配对重定义 → 每个实例跑**自己**对应物的新实现 | 全绿：`u1-a→u2-a`、`u1-b→u2-b`、`kept=2/2` |

终局判据是"实例调用 `kind()` 返回什么"（业务行为 + 实例身份），不使用类名、映射计数、`AlignmentStats`
或日志文本；统计量只在 `results/*.log` 里作诊断记录。

## 4. 诊断读数（不作判据）

`results/analysis-main.log`：

```
AlignmentStats[T1=0, T2=0, T3=0, T4=0, ambiguous=0, ambiguousPairs=6, topology=0,
               topoCandBefore=9, topoCandAfter=9, new=3, orphans=3, bodySim=0, zeroScanPair=0]
```

- Tier1 命中 0、Tier3 命中 0、Tier4 命中 0：没有任何一层"配上了"。
- `ambiguousPairs=6` = 3 个旧候选 × 2 个非己新候选，即真实的多对多；`topoCandBefore/After` 都是 9，
  拓扑过滤**没有**消除歧义（9 = 3×3 的全部候选对）。
- `orphans=3`、未分配新槽位 3（`Host$4..6`）、错误映射 0。
- 非严格模式的告警原文点名了三个孤儿类、它们各自**扫描可见存活实例数=1**、候选取自全部三个新类，
  并给出 `RESTART` / `@RemoldReinit` 处置路径（`[ANON_ALIGN] …`，见同一份 log）。

## 5. 变异（单点击杀）

`battle_mutation` 只打产品实现，本批次只新增 `tests/`，会被拒改；等价单点击杀放在载体里，且**只红一条**：

- **把 fail-closed 判决换成"按 ordinal 造双射"** → `live/naive-ordinal` 红在
  `live[naive-ordinal]: old instances kept their own identity under the ordinal mapping (0/3)`。
- 另两条对照保证"变绿不可能是假阳性"：`analysis/unique` + `live/unique` 证明安全门不会误拒绝明确可识别的
  候选（否则"全拒绝"也能让主场景变绿）；`commit/main` 证明提交阶段不会把孤儿旧名让给新类。

## 6. 边界（能说什么、不能说什么）

- 能说：在这套夹具与这个基线（`feat/anon-topology`）上，三个同形候选在全证据面上不可区分，严格模式
  **拒绝**该组；非严格模式把它们全部孤儿化并给出新编号；旧实例在拒绝后仍执行旧行为。
- 能说：安全门不会误拒唯一证据组（2/2 正确配对并按对应物跑新实现）。
- 不能说：非严格模式的"孤儿化"等于安全 —— 它只是保守退化；用户看到的"热更成功"对这些实例**不生效**，
  log 里有明文告警，但这不等于覆盖。
- 不能说：`LayoutGate` 的布局判定被本载体覆盖（本载体的候选无字段、无基类变化）。
- 不能说：Kotlin `$1` 命名形态、局部变量改名、深度 >1 的级联树；那些属于其他 Tier（见
  `docs/topology/04-tiers-and-rejection.md`）。
- 与 LA-X02（100 类大规模重排）**不共享判据**：两者各有独立载体、独立 Oracle。

## 7. 复现

```bash
bash tests/adversarial/anon-ambiguity/run.sh --strict      # 7 行（约 30 秒，含构建）
bash tests/adversarial/anon-ambiguity/run.sh --only live   # 只跑实例层
JBR_HOME=… bash tests/adversarial/anon-ambiguity/build.sh   # 只编译（api+core 源码 + 夹具 + 探针）
```

现场：`results/<layer>-<control>.log`；可调 `AA_TIMEOUT`（默认 300s）。`build.sh` 需要 `JBR_HOME` 的
`javac`、ASM jar 与一个 `jar` 工具（JBR SDK 不附 `jar`）。
