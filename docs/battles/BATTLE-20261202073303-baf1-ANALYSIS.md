# 战报 · 战役 battle-20261202073303-baf1

> **文档类型**：审计记录（战役实证战报；全局实现状态以 [docs/status.md](../status.md) 为准）

> 生成时间 2026-12-02T07:40:25.014Z · 阶段 reported · 基线 feat/dangling-inventory@2868c0356d8e · 证据 6 条（已作废 0）

## 1. 目标
为风险 42 的修复排期摸清影响面（只出清单，不改代码）：盘点仓库内所有 RemovedMemberScanner / decideLayout / LayoutDecisionEngine 的调用点，标出哪些没有传 classToPath（或传了但可能为空/不覆盖读者输出根），哪些既有载体与测试的接受结论依赖了 dangling=0（含 docs 与战报里的结论）；给出已合并结论是否需要降级的判断。同时在 plan.tsv 给「未真机验证」的条目打标记（如 MX-X02 / MX-INV-3 / 不死分支）：格式保持 check.sh 可解析，并在 EXTREME 散文里同步口径。

## 2. 批次结果
| 批次 | 标题 | 耦合 | 状态 | 提交数 | 探针(通过/终态) | 红基线 | 变异(击杀/总) | 合流 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| INV | 只读盘点：哪些载体/调用点没传 classToPath，哪些接受结论依赖了 dangling=0；并给未真机验证条目打标记 | low | merged | 1 | 4/4 | 0 | 0/0 | ✓ |

### 2.1 台账口径
- **终态探针**：`expect_exit=0` 的活跃探针，计入 `通过/终态` 分母；同一 batch+label 只有最后一条是终态。
- **红基线**：`expect_exit≠0`，只证明“期望失败确实发生”（TDD 红基线），单独计数，**不进终态分母**。
- **已作废**：`battle_invalidate` 排除；**SUPERSEDED**：被同 batch+label 的后续证据覆盖，均不计入终态。

### 2.2 结构变更摘要（git diff --numstat，客观事实）
| 批次 | 文件 | +/- | 标记 |
| --- | --- | --- | --- |
| INV | docs/adversarial/10-mx-inv3-capture-contract.md | +6 / -0 |  |
| INV | docs/adversarial/14-dangling0-inventory.md | +95 / -0 |  |
| INV | docs/status.md | +1 / -1 |  |
| INV | docs/testing/EXTREME-ADVERSARIAL-PLAN.md | +7 / -0 |  |
| INV | tests/adversarial/mixin-capture/README.md | +4 / -0 | ⚠ 测试/构建/CI |
| INV | tests/adversarial/plan-audit/plan.tsv | +2 / -2 | ⚠ 测试/构建/CI |

> ⚠ 有 2 个测试/构建/CI 相关文件被改动：主指挥官应追问是否削弱了断言或门禁（diffStat 只陈述事实，不做裁决）。

## 3. 不变量证据矩阵
| 不变量 | 声明 | 覆盖证据 |
| --- | --- | --- |
| V1 | 只读盘点：不改 core/src、plugin-mixin/src 与任何载体代码 | 202612020736, 202612020740 |
| V2 | 清单必须可复核：每条带 文件:行 与「传/未传 classToPath」的实测证据；依赖 dangling=0 的结论要点名到文档与战报 | 202612020736, 202612020736, 202612020740 |

### 3.1 变异语义锚点（变异点 → 变红用例 → 不变量）
| 批次 | 变异点 | 变红用例 | 不变量 |
| --- | --- | --- | --- |
| - | 无有效击杀变异 | - | - |

## 4. 实证台账（压缩）
- [ev-20261202073636-b4a6] probe 批次 INV · exit 0 · PASS · stdout fd2a56fdc473
- [ev-20261202073644-6010] probe 批次 INV · exit 0 · PASS · stdout 709b45f7f28b
- [mrg-20261202073701-0728] merge 批次 INV · OK · c6dc498
- [ev-20261202073702-e9f0] probe 批次 INV · exit 0 · PASS · stdout e3b0c44298fc
- [ev-20261202073703-f525] probe 批次 INV · exit 0 · PASS · stdout 6a3f0f717d77
- [ev-20261202074009-d8ce] probe 批次 - · exit 0 · PASS · stdout 7eea85836867

## 5. 机械缺口与风险 (0)
- 无

## 5.1 已接受局限 / 挂账债务 (7)
- **盘点结果（给 42 排期用的影响面）**：`RemovedMemberScanner.scan` 生产调用点 **2 处**（`DynamicRedefineExecutor.java:490`、`BatchLayoutCoordinator.java:659`），`decideLayout` 消费点 **2 处**（`:498`、`BatchLayoutCoordinator:760`）；`LayoutDecisionEngine` 是纯函数、不自行取根，只继承上游 scan 的覆盖。**未传 `classToPath` 的生产调用点：0 个**。
- **但有两处「传了仍覆盖不足」（这才是 42 的真实风险面）**：①`DynamicRedefineExecutor:490` 只传 `Map.of(className, classFile)` —— 根集 = **该类自己的输出根**，其它模块/jar 的读者枚举不到（`classFile==null` 时不进 scan，属 fail-closed，安全）；②`BatchLayoutCoordinator:659` 传批次 map，而它**只含有磁盘落点的类**，条目在 `BatchHotswapExecutor:598/:635` 被 `remove` ⇒ **整批无落点即根集空 = 风险 42 的形态**。
- **依赖 `dangling=0` 的结论 6 条，需降级标注 4 条**（契约 §2.1 两行、§2.2 R3 方法行、status 风险 41 的 R3 方法条、`mixin-capture/README.md`），已各加一行「依赖 `dangling=0`，受风险 42 影响」。**未撤回任何结论**：墓碑那条依据的是 `[MIXIN-ALIGN]`（与读者扫描无关），R3 方法那条本身就是风险 42 的漏报案例。
- **未判定 1 项（不许当成已判）**：`docs/status.md:114/115/117` 三条机制行所依赖的经验证据（`P05Probe` / `ReaderScanProbe`）**是否也经过 `scan` 吃根集**——需逐行读 §13.6 的装配代码才能判。缺这一项 = 那三条机制行的证据强度尚未确认。
- **边界（必须记住）：本批只做了静态盘点，没有运行期观测**。所以「P1/P2 在实际运行里是否真的根集为空」仍是**未观测**；42 修复时应先补 `roots=N` / `post=M` 的运行期读数，再谈改 `scanned()` 三态。
- **表口径**：`plan.tsv` 的 `MX-X02` / `MX-INV-3` 在 `env` 列加 `[未真机验证]`（`env` 不参与校验，7 列与 status 枚举不变）→ `check.sh` **exit 0**（`rows=74 declared=74`、`PARTIAL=34 MISSING=13`）。EXTREME 散文同步该标记含义，并说明**死分支修复在表里没有对应行**（它是缺陷修复，记在 `docs/battles/` + `CHANGELOG.md`）。
- **用户要求的两条「不动但记账」已落**：`twoPhaseProbe` 的 JIT 预热断言与 `BuildTriggerTest` 的 marker 时序用例只记录不修；后者已写死触发条件「**再红一次就单独立项**」，并留了一句反向的话——`DeadBranchDynamicTest` 虽已还原 `logger`/`inst`/`PENDING`/`bytecodeCache`/VM 失败标志，但**「已还原」不等于「排除嫌疑」**。

## 6. 下一步
- 可执行 battle_audit 复核；通过后 battle_seal 结案。
