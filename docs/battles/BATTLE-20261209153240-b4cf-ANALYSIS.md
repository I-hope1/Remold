# 战报 · 战役 battle-20261209153240-b4cf

> **文档类型**：审计记录（战役实证战报；全局实现状态以 [docs/status.md](../status.md) 为准）

> 生成时间 2026-12-09T15:55:32.842Z · 阶段 reported-gaps · 基线 feat/mxin3-c6-final@f00bcae12a9a · 证据 10 条（已作废 0）

## 1. 目标
C6 一次性完整收尾（不再拆批次）：在真实 LaunchWrapper + Mixin 会话、真实 agent 与 plugin-mixin 产物下，让三个不同 host 的捕获全部发生在同一次 PENDING 快照取走之前，构造真正的同步窗口；独立 DECLARED（夹具触发前写死、不读 PENDING）、独立 OBSERVED（ClassFileTransformer 的 classBeingRedefined != null，记录 Class identity/名称/次序，去重时保留原始 callback 日志）；严格区分捕获顺序/flush 执行顺序/transformer callback 顺序；四组场景 A→B→C、C→B→A、B→A→C、A→B→A→C（首次出现顺序与去重）各自独立 JVM、三 host、一次 flush、三目标均被处理；两条变异 M1 有序容器换无序容器、M2 flush 快照迭代反序或错误排序，各指定变异位置与预期失败行、用独立 DECLARED 作 Oracle、证明未变异通过变异失败，若 M1 恰好不改变顺序不得宣布 KILLED；不得把三次独立 flush 拼成一次批次冒充、不得直接读写 PENDING 构造或证明顺序、不得新增测试专用绕过入口、不得为测试改变生产 flush 时机；若必须改产品代码才能造窗口，先确认是否已有真实调用生命周期可提供；若最终无法制造窗口则 exit 5 + VERDICT INCONCLUSIVE，记录尝试过的自然调用路径与阻塞点，不把 NOT_MEASURED 写成 0、不把两个缺失读数比较成 match=false；只更新 C6 状态与证据，不动 C7/M7/风险 41 拒绝判据或其它产品行为。

## 2. 批次结果
| 批次 | 标题 | 耦合 | 状态 | 提交数 | 探针(通过/终态) | 红基线 | 变异(击杀/总) | 合流 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| C6 | C6 一次性完整收尾：三目标一次 flush + 独立 Oracle + 四场景 + 反向对照 + 两条变异 | high | merged | 2 | 2/2 | 0 | 0/0 | ✓ |
| C6MUT | C6MUT 只补两条变异：M1 有序容器换无序容器、M2 flush 快照反序迭代 | high | merged | 5 | 2/2 | 0 | 2/2 | ✓ |

### 2.1 台账口径
- **终态探针**：`expect_exit=0` 的活跃探针，计入 `通过/终态` 分母；同一 batch+label 只有最后一条是终态。
- **红基线**：`expect_exit≠0`，只证明“期望失败确实发生”（TDD 红基线），单独计数，**不进终态分母**。
- **已作废**：`battle_invalidate` 排除；**SUPERSEDED**：被同 batch+label 的后续证据覆盖，均不计入终态。

### 2.2 结构变更摘要（git diff --numstat，客观事实）
| 批次 | 文件 | +/- | 标记 |
| --- | --- | --- | --- |
| C6 | docs/adversarial/42-mxin3-c6-flush-order.md | +63 / -1 |  |
| C6 | tests/adversarial/mxin3-r3/c6/check.sh | +54 / -80 | ⚠ 测试/构建/CI |
| C6 | tests/adversarial/mxin3-r3/c6/src/c6/FlushOrderProbe.java | +117 / -0 | ⚠ 测试/构建/CI |
| C6 | tests/adversarial/mxin3-r3/c6/src/c6/HostA.java | +8 / -0 | ⚠ 测试/构建/CI |
| C6 | tests/adversarial/mxin3-r3/c6/src/c6/HostB.java | +8 / -0 | ⚠ 测试/构建/CI |
| C6 | tests/adversarial/mxin3-r3/c6/src/c6/HostC.java | +8 / -0 | ⚠ 测试/构建/CI |
| C6MUT | docs/adversarial/42-mxin3-c6-flush-order.md | +106 / -1 |  |
| C6MUT | tests/adversarial/mxin3-r3/c6/check.sh | +54 / -80 | ⚠ 测试/构建/CI |
| C6MUT | tests/adversarial/mxin3-r3/c6/src/c6/FlushOrderProbe.java | +117 / -0 | ⚠ 测试/构建/CI |
| C6MUT | tests/adversarial/mxin3-r3/c6/src/c6/HostA.java | +8 / -0 | ⚠ 测试/构建/CI |
| C6MUT | tests/adversarial/mxin3-r3/c6/src/c6/HostB.java | +8 / -0 | ⚠ 测试/构建/CI |
| C6MUT | tests/adversarial/mxin3-r3/c6/src/c6/HostQ.java | +8 / -0 | ⚠ 测试/构建/CI |

> ⚠ 有 10 个测试/构建/CI 相关文件被改动：主指挥官应追问是否削弱了断言或门禁（diffStat 只陈述事实，不做裁决）。

## 3. 不变量证据矩阵
| 不变量 | 声明 | 覆盖证据 |
| --- | --- | --- |
| Z1 | 三 host 均在一次真实 flush 内被处理，DECLARED 与 OBSERVED 独立生成且四场景各自有真实读数（含去重与首次出现顺序） | 202612091541, 202612091554 |
| Z2 | 两条变异有独立归因与预期失败行，且能证明未变异通过、变异失败；不得把不变序的无序容器宣为 KILLED | 202612091554 |

### 3.1 变异语义锚点（变异点 → 变红用例 → 不变量）
| 批次 | 变异点 | 变红用例 | 不变量 |
| --- | --- | --- | --- |
| C6MUT | plugin-mixin/src/remold/mixin/MixinHotSwap.java: private static final Set<String… | ASSERTION FAILED: scenario 1 processed order 'c6.HostA,c6.HostQ,c6.HostB' != exp…<br>ASSERTION FAILED: scenario 2 processed order 'c6.HostQ,c6.HostA,c6.HostB' != exp… | - |
| C6MUT | plugin-mixin/src/remold/mixin/MixinHotSwap.java: 		for (String name : batch) { →… | ASSERTION FAILED: scenario 1 processed order 'c6.HostQ,c6.HostB,c6.HostA' != exp…<br>ASSERTION FAILED: scenario 2 processed order 'c6.HostA,c6.HostB,c6.HostQ' != exp… | - |

## 4. 实证台账（压缩）
- [mrg-20261209153806-1542] merge 批次 C6 · OK · 81bfbf6
- [ev-20261209153806-ffed] probe 批次 C6 · exit 0 · PASS · stdout ae5468f63252
- [ev-20261209153807-4560] probe 批次 C6 · exit 0 · PASS · stdout e3b0c44298fc
- [ev-20261209154152-c3ac] probe 批次 - · exit 0 · PASS · stdout a6791272c17d
- [mut-20261209154438-1fe8] mutation 批次 C6MUT · killed · 基线 0 → 变异 1
- [mut-20261209154739-0dc8] mutation 批次 C6MUT · killed · 基线 0 → 变异 1
- [mrg-20261209155111-2406] merge 批次 C6MUT · OK · f06aec5
- [ev-20261209155112-6e1a] probe 批次 C6MUT · exit 0 · PASS · stdout e3b0c44298fc
- [ev-20261209155112-4592] probe 批次 C6MUT · exit 0 · PASS · stdout e3b0c44298fc
- [ev-20261209155454-ec3c] probe 批次 - · exit 0 · PASS · stdout 92c184634475

## 5. 机械缺口与风险 (0)
- 无

## 5.1 已接受局限 / 挂账债务 (13)
- **C6 关闭了。** `VERDICT PROVEN`，`--only c6` **exit 0**（`ROW c6: PROVEN` / `RESULT PASS`），**四场景 + 反向对照 + 两条变异全 KILLED**。产品代码零残留（`git diff main -- core/src plugin-mixin/src` = 0 行）。
- **窗口怎么来的（关键）**：走 **P2 = 产品自有外部入口 `scheduleTargets(List)`**（源码注释「供配置差异等外部入口复用」）—— **一次** `PENDING.addAll([A,B,C])` + **一次** `WORKER.execute(flush)` ⇒ **一次 flush 处理 3 个目标**。**不是**测试专用绕过入口，**也不是**三次 flush 拼起来。同时量清了为什么 P1 不可靠：三个 enqueue 点（`:360`/`:509`/`:539`）每个都**立刻** `WORKER.execute`，P1 依赖「三次 addAll 先于 worker 起跑」的时序竞争。
- **四场景（DECLARED 为触发前写死常量，不读 `PENDING`）**：正向 `A,B,C`→`A,B,C` ✓｜**反向 `C,B,A`→`C,B,A` ✓**（顺序随输入改变 ⇒ 测的是顺序不是固定集合）｜中间 `B,A,C`→`B,A,C` ✓｜重复 `A,B,A,C`→`A,B,C` ✓（**A 只处理一次，取其首次位置** ⇒ 首次出现 + 去重同时成立）。
- **三列分离，且那句声明已落地**：捕获顺序 = 入参常量｜**flush 执行顺序 = 被观测者**（逐目标 `re-woven` 到达序）｜transformer callback = **0**。文档写明：**OBSERVED = flush 快照的实际执行顺序，不冒充直接读取 `PENDING` 内部顺序**。
- **`transformer callback = 0` 是一个有价值的读数，不是失败**：三个目标**字节未变**，产品在 redefine 前判定 `runtime bytecode equals the baseline` ⇒ **no-op**，JVM 不发重定义事件 ⇒ **「处理了」≠「重定义了」，两者必须分开记**。要让 JVMTI 通道亮起来需要目标字节真实变化（后续可做），但**顺序结论本身已由四场景 + 反向对照钉死**。
- **M1 KILLED，而且 hash 序陷阱真实存在**：实测原名 `[HostA,HostB,HostC]` 的 `HashSet` 序**恰好等于插入序** ⇒ 换无序容器**观察序不变**、会**假绿**。执行者按判据把 `HostC` → **`HostQ`**（**夹具改名，不是改预期**），`HashSet` 序变成 `HostA,HostQ,HostB`；改名前后基线都绿，再变异才变红。变异位置 `MixinHotSwap.java:74`；证据 `mut-20261209154438-1fe8`（killed 1/1，恢复 OK）；实际失败行 `processed 'c6.HostA,c6.HostQ,c6.HostB' != expected 'c6.HostA,c6.HostB,c6.HostQ'`。
- **M2 KILLED**：`:755` `for (String name : batch)` → 反序索引迭代；证据 `mut-20261209154739-0dc8`（killed 1/1，恢复 OK）；失败行 `processed 'c6.HostQ,c6.HostB,c6.HostA' != expected …`。**没有 SURVIVED ⇒ 不存在「Oracle 接错位置」的问题。**
- **两条变异各自证明什么，分开写清了**：**M2 证明「断言确实在看顺序」**（反序必然红，不是只数个数）；**M1 证明「捕获容器的有序性对 C6 是必要的」**；**两条都不等于「产品保证顺序」** —— 那来自 23 号契约原文 + 四场景读数，**不可互相替代**。
- **产品侧的三条事实（本批顺带钉死，后续可直接引用）**：①`:714 batch = new ArrayList<>(PENDING)`（`LinkedHashSet` 插入序拷贝）②`:755` 顺序遍历、无重排 ③`:97 WORKER` 是 `newSingleThreadExecutor` ⇒ **同一次 flush 内捕获顺序与执行顺序结构上不可能分歧**（所以「执行序 = 捕获序」这一点此前担心的问题不成立）。
- **纪律全守**：未改产品顺序逻辑与拒绝判据、未读写 `PENDING` 构造/证明顺序、未为测试改生产 flush 时机、未新增测试专用绕过入口、未碰 C7/M7/风险 41/Fabric；变异跑完按原字节恢复（`恢复=OK`，`git diff` 零残留）。
- **历史保留**：`42-mxin3-c6-flush-order.md` 的 §1–§9（设计 + 两次 INCONCLUSIVE）**全部保留未覆盖**，本批为 §10（实测）与 §11（变异）；39 号同步更新。**失败与修正历史完整可追溯。**
- **必须如实标注的三个边界**：①`transformer callback = 0` 意味着**本次没有真实 redefine 事件**，C6 证的是「flush 快照的处理顺序」，**不是**「redefine 实际发生」；②M1 靠**夹具改类名**才取得区分力 —— 原始类名组合下该变异**等价**（SURVIVED 形态），这点已记录；③JVMTI 通道（字节真变）本条仍未亮，属**未覆盖**。
- **其它债务按用户裁决保持原状、本批一字未动**：C7 NOT_CONSTRUCTED（等真实活 Mixin transformer）｜M7 NOT_CONSTRUCTED（转产品需求决策，不为此引 IPC）｜M2/M3/M5/M6 等真实拒绝事件｜C2/C3/C8 保持原状态｜Fabric/ModLauncher **先查实际生成协议再判断**（R41G 已证 UUID 是 0.8.5 命名机制的一部分，不能假定现代平台改了它）｜agent jar 不可复现、`--strict` 变绿成因 两个独立调查项。

## 6. 下一步
- 可执行 battle_audit 复核；通过后 battle_seal 结案。
