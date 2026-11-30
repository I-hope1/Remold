# TX-CRIT：Stage C 失败后的运行时可信度

> **文档类型**：实测记录（本文件只记录读法与读数口径；机制状态与残余风险以 [`docs/status.md`](../../../docs/status.md) 为准）

```
bash tests/adversarial/txcrit/run.sh            # 五个场景，逐场景一个真实 JBR 子进程
bash tests/adversarial/txcrit/run.sh --strict    # CI 口径：任何真实场景非 RECOVERABLE 即非零退出
bash tests/adversarial/txcrit/run.sh --only injected-persistent
```

## 判据

四态，必须二选一写死，**不允许"没报错就算好"**：

| 状态 | 含义 | 处置 |
|:--|:--|:--|
| `RECOVERABLE` | 全部行为判据通过，且之后一次合法热更落地 | 可继续热更 |
| `POISONED` | 进程还活着，但一致性不可证 | 需要重启 |
| `VM_FATAL` | JVM/子进程已死（保留 `hs_err`） | 重启 + 上报缺陷 |
| `INCONCLUSIVE` | 载体无法判定 | **永远不算绿** |

行为判据（禁止用 `PatchReport` 文本、异常类型、进程存活代替）：哪个体在跑、Stage B 补的字段值是否留存、
已提交源码基线是否推进、changeset 台账是否**只**前进一次、后续一次合法热更是否落地。

## 场景与故障源（不许混算）

| 场景 | 故障源 | 它到底证明了什么 |
|:--|:--|:--|
| `control` | 无 | 真实两阶段路径仍能热更；同时证明注入缝默认关闭 |
| `injected` | 边界注入（`-Dremold.test.stageCInjectedFailure`），只失败 1 轮 | **仅** Remold 事务记账：失败轮之后的 requeue 重试在同窗口内把类推进到新体 |
| `injected-persistent` | 边界注入，失败持续多轮（含被 requeue 的单阶段重试） | 失败批次**停在 Stage-A-consistent 态**（新结构 + 旧体 + B 阶段已补字段），基线/台账都不推进；解除注入后一次合法热更可落地 |
| `injected-stuck` | 边界注入且**永不解除**（负控） | 必须判 `POISONED`；若这里变绿，说明判定机器已经失去"没有安全续跑"的表达力 |
| `real-jvm-reject` | 真实 JVM 拒绝（删方法：Stage A 骨架保留、Stage C 字节不再声明） | 真实拒绝语义下的行为终局 |

**注入只能证明事务状态处理，不是 JBR 真实失败行为的证据**；真实结论只来自 `real-jvm-reject`。

## 注入缝（生产默认关闭）

`TwoPhaseCoordinator.RedefineOperation` 包可见，`STAGE_C_OPERATION` 默认 `null`：Stage C 原样调
`Instrumentation.redefineClasses`，不新增公开 API。武装参数（只给测试子进程）：

| 参数 | 作用 |
|:--|:--|
| `-Dremold.test.stageCInjectedFailure=<fqcn>` | 该类需有公开无参构造 + `boolean redefine(ClassDefinition[])`（鸭子类型，避免跨加载器 `instanceof` 失效）；返回 `false` 表示"这一次放行真实 redefine" |
| `-Dremold.test.stageCInjectedRounds=N` | 前 N 个两阶段轮次的 Stage C **bulk + 每一条逐类重试**都注入失败。**为什么需要它**：一轮里 bulk 失败后 Remold 会退化为逐类重试，一次性抛错会被重试吃掉，类最后照样收敛到新体，失败态根本观察不到 |
| `-Dremold.test.stageCInjectedSinglePhase=true` | 让注入同时覆盖被 requeue 的**单阶段**重试。默认关；不开时 `injected-persistent` 会退化成 `injected`（重试成功即收敛） |

武装时一定打 `[HOTSWAP-TEST] ... INJECTED ...` 的 `warn`，日志里任何一次失败都能看出是不是被注入的。
守卫用例：`tests/src/remold/StageCSeamDefaultOffTest.java`（缝默认 `null` + 未武装时真的走到 `redefineClasses`）。

## 产物

`results/summary.tsv`（`场景/状态/退出码/耗时/hs_err`）、`results/logs/<场景>.log`（含 `OBS txcrit.*` 观测行与
`TXCRIT-VERDICT` 判决行）、`results/logs/<场景>.hs_err`（有则判 `VM_FATAL`）。`results/` 已 gitignore。

## 变异检查（口径：`battle_mutation` logic，跑 `bash tests/adversarial/txcrit/run.sh --strict`）

| 变异 | 结果 | 被哪条判据击杀 |
|:--|:--|:--|
| `VcsCommitGate.shouldCommit` 恒返回 `true`（失败批次也允许提交） | KILLED | 失败批次后台账头必须不动 |
| Stage C 逐类失败被计为 `successfulClasses`（失败被抹成成功） | KILLED | 失败轮不得推进台账 / 后续只前进一次 |
| Stage C 把 rollback 组回填为成功（清空 `rolledBackClasses`） | **SURVIVED** | 无——夹具是单个普通类，从不构成"宿主 + 匿名类"组，该分支未被跑到 |

第三条存活如实记录：它属于"批量里宿主与匿名类不一致"那条分支（`TX-X03` 的邻居），
需要带 lambda / 匿名类的夹具才会进入，本批次夹具刻意保持最小以隔离 Stage C 失败语义，故不在本批补，
作为已接受的覆盖缺口。
