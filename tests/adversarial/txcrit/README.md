# TX-CRIT：Stage C 失败后的运行时可信度

> **文档类型**：实测记录（本文件只记录读法与读数口径；机制状态与残余风险以 [`docs/status.md`](../../../docs/status.md) 为准）

```
bash tests/adversarial/txcrit/run.sh            # 七个场景，逐场景一个真实 JBR 子进程
bash tests/adversarial/txcrit/run.sh --strict    # CI 口径：状态必须与声明一致，且硬判据不得破
bash tests/adversarial/txcrit/run.sh --only group-inject
```

## 判据

四态，必须二选一写死，**不允许"没报错就算好"**：

| 状态 | 含义 | 处置 |
|:--|:--|:--|
| `RECOVERABLE` | 全部行为判据通过，且之后一次合法热更落地 | 可继续热更 |
| `POISONED` | 进程还活着，但一致性不可证（见下方"hazard"） | 需要重启 |
| `VM_FATAL` | JVM/子进程已死（保留 `hs_err`） | 重启 + 上报缺陷 |
| `INCONCLUSIVE` | 载体无法判定 | **永远不算绿** |

判据分三类，写进 `results/criteria/<场景>.tsv`（`<名字>\t<true|false>\t<hard|hazard|info>`）：

- **hard**：本批次的不变量，**无论期望状态是什么都必须成立**（例：失败批次不得推进 changeset 台账）。
  破一条 `--strict` 就非零退出——所以"期望 POISONED"不会把实现变异藏起来。
- **hazard**：记录到就要判 `POISONED`，但**它正是该场景要来暴露的现象**（例：宿主与匿名类各跑一套体）。
- **info**：只记录不影响判决（例：`sourceBytecodeCache` 可能短暂落后于运行期基线，且它是内部表不是业务观测）。

行为判据（禁止用 `PatchReport` 文本、异常类型、进程存活代替）：哪个体在跑、Stage B 补的字段值是否留存、
changeset 台账是否**只**前进一次、后续一次合法热更是否落地。
`hs_err` 的搜索位置在汇总表上方显式打印（`results/logs/<场景>.hs_err`，由 `-XX:ErrorFile` 指定）；
`no` 的含义是"子进程退出后该文件不存在"，即没有 JVM 致命错误报告。

## 场景与故障源（不许混算）

| 场景 | 故障源 | 期望状态 | 它到底证明了什么 |
|:--|:--|:--|:--|
| `control` | 无 | `RECOVERABLE` | 真实两阶段路径仍能热更；同时证明注入缝默认关闭 |
| `injected` | 边界注入，只失败 1 轮 | `RECOVERABLE` | **仅**事务记账：失败轮之后 requeue 的单阶段重试在同窗口内把类推进到新体 |
| `injected-persistent` | 边界注入，持续多轮（含 requeue 的重试） | `RECOVERABLE` | 失败批次停 **Stage-A-consistent** 态（新结构 + 旧体 + B 阶段已补字段），台账/基线不推进；解除注入后一次合法热更可落地 |
| `group` | 无（对照） | `RECOVERABLE` | 宿主 + 被重新编号的匿名类**整组**真的能生效——证明 group 路径确实被走到 |
| `group-inject` | 边界注入，持续多轮 | `POISONED` | **实测缺口**：宿主停在旧体，而两个匿名类已经跑新体 ⇒ 组半生效、一致性不可证 ⇒ 需要重启 |
| `group-stuck` | 组 + 注入**永不解除** | `POISONED` | 组的"失败不清除"形态；判定与 `group-inject` 一致 |
| `injected-stuck` | 边界注入且**永不解除**（负控） | `POISONED` | 必须判 `POISONED`；若这里变绿，说明判定机器已经失去"没有安全续跑"的表达力 |
| `real-jvm-reject` | 真实 JVM 拒绝（删方法：Stage A 骨架保留、Stage C 字节不再声明） | `RECOVERABLE` | 真实拒绝语义下的行为终局 |

**注入只能证明事务状态处理，不是 JBR 真实失败行为的证据**；真实结论只来自 `real-jvm-reject`。

**为什么要有 `group`/`group-inject`**：单个普通类的夹具永远不构成"宿主 + 匿名类"组，于是 Stage C 的
host/anonymous 一致性分支与它的 rollback 集合一次都跑不到——一个把 rollback 集合回填成"成功"的实现变异
在只有单类夹具时是**不可见**的（实测 survived，见下方变异表）。group 夹具在 v2 里插到最前面一个匿名类，
使 javac 把幸存者重新编号（`$1,$2 -> $2,$3`），对齐器必须按形状把两个幸存者配对回来，这才产生真实的
`AlignmentTransaction` 与真实的 rollback 集合。

## 注入缝（生产默认关闭、可逆武装）

`TwoPhaseCoordinator.RedefineOperation` 包可见，`STAGE_C_OPERATION` 默认 `null`：Stage C 原样调
`Instrumentation.redefineClasses`，不新增公开 API，异常传播路径不变。武装参数（只给测试子进程）：

| 参数 | 作用 |
|:--|:--|
| `-Dremold.test.stageCInjectedFailure=<fqcn>` | 该类需有公开无参构造 + `boolean redefine(ClassDefinition[])`（鸭子类型 + 按 TCCL/系统/自身 loader 依次查找，避免 agent 与探针跨加载器 `instanceof` 失效）；返回 `false` 表示"这一次放行真实 redefine" |
| `-Dtxcrit.armFile=<path>` | **可逆武装**：文件存在时该次 redefine 抛 `UnmodifiableClassException`，文件不存在就放行真实调用。探针在需要失败的那一刻创建、在恢复轮之前删除，因此基线轮永远不会被注入 |
| `-Dremold.test.stageCInjectedRounds=N` | 前 N 个两阶段轮次的 Stage C **bulk + 每一条逐类重试**都算"武装轮"。**为什么需要它**：一轮里 bulk 失败后 Remold 会退化为逐类重试，一次性抛错会被重试吃掉、类照样收敛到新体，失败态根本观察不到 |
| `-Dremold.test.stageCInjectedSinglePhase=true` | 让注入同时覆盖被 requeue 的**单阶段**重试（默认关）。不开时 `injected-persistent` 会退化成 `injected`：重试成功即收敛 |

武装时一定打 `[HOTSWAP-TEST] ... INJECTED ...` 的 `warn`，任何一次被注入的失败都能在日志里认出来。
守卫用例：`tests/src/remold/StageCSeamDefaultOffTest.java`（缝默认 `null` + 未武装时真的走到 `redefineClasses`）。

## 最小修复方案建议（**未实施**，本批次边界是"先只加观测"）

1. 该摘要行改为条件措辞：只有在"本轮结束后该类仍在 stage A 且不在 requeue 队列里"时保留 `RESTART is required`；
2. 已排队 requeue 时改写为 `stayed at stage A; a retry is queued`（不出现 RESTART）；
3. 重试真正成功后补一条 `superseded` 说明，把先前的 RESTART 提示显式作废；
4. 对应 `docs/status.md` 的机制状态条目与本文件读数一并更新；
5. 回归：`txcrit` 的 `injected` 场景已有"先失败后同窗口收敛"的夹具，可直接断言"无 RESTART 字样或已被 superseded"。

## 变异检查（口径：`battle_mutation` logic，跑 `bash tests/adversarial/txcrit/run.sh --strict`）

| 变异 | 结果 | 被哪条判据击杀 |
|:--|:--|:--|
| `VcsCommitGate.shouldCommit` 恒返回 `true`（失败批次也允许提交） | KILLED | `failedStageC-ledgerNotAdvanced` / `group-failed-ledgerNotAdvanced` |
| Stage C 逐类失败被计为 `successfulClasses`（失败被抹成成功） | KILLED | 同上（台账被推进） |
| Stage C 把 rollback 组回填为成功（清空 `rolledBackClasses`） | KILLED（补 group 夹具后） | `group-failed-ledgerNotAdvanced` |

**第三条仍然 survived，且原因已实测钉死（挂账）**：

- `mut-20261130093647-4329`（补组夹具前）：3 trial 击杀 2 —— 单类夹具从不构成组，分支不可达。
- `mut-20261130101214-0add`（补组夹具 + 修好 `run.sh` 硬判据门后）：3/3 击杀。但**该结论不可信**——
  随后发现那次击杀来自把 `group-failed-ledgerNotAdvanced` 当硬判据，而它在组层面本来就会变红。
- 复核（手动施加同一变异、同口径对跑）：把 rollback 组回填为成功后，`group-inject` / `group-stuck` 的
  **全部读数逐字相同**——`groupAfterFailure`（`stage=v1 / first=first-v2:1 / second=second-v2:s`）、
  已提交 changeset 的名字集合（`[GroupHost, GroupHost$1, GroupHost$2]`）、台账头、源码基线都不变。
- 原因：① 阶段 A 已把宿主的新结构提交，所以 changeset **本来就**点名宿主，"组被计入成功"在台账上看不出来；
  ② 匿名类那半是通过注入器路径生效的，不经过 Stage C 的 rollback 集合；③ 宿主跑旧体这一点在变异前后一致，
  因为它由阶段 A/C 决定，而不是由 `rolledBackClasses` 决定。
- 结论：这条变异**对本探针可见的产品级观测不可分辨**，不是"断言写弱了"。它只能靠读 `RedefineOutcome.rolledBack`
  本身来判，而按本批次口径（禁止用内部对象/报告文本判据）不这么做。作为已接受的覆盖缺口挂账。

## 产物

`results/summary.tsv`（`场景/状态/退出码/耗时/hs_err`）、`results/criteria/<场景>.tsv`（逐条判据真值表）、
`results/logs/<场景>.log`（含 `OBS txcrit.*` 观测行、`[HOTSWAP-TEST]` 注入行与 `TXCRIT-VERDICT` 判决行）、
`results/logs/<场景>.hs_err`（有则判 `VM_FATAL`）。`results/` 已 gitignore。
